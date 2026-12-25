# Prairie Star ingest-and-merge service

Takes the health plan's member and claims exports, merges them into one record per person, and gives each care manager a prioritised list of people to call. All data in this repo is synthetic.

- Live service: https://prairie-star-ingest.onrender.com (`/healthz`, `/readyz`)
- Everything else needs a token, which is supplied with the submission.
- [PLAN.md](PLAN.md) is the plan written before the code, with the alternatives considered.

## Run it

You need Java 21 and Docker.

```bash
docker run -d --name prairie-pg -p 127.0.0.1:5432:5432 -e POSTGRES_HOST_AUTH_METHOD=trust -e POSTGRES_DB=prairie postgres:17
until docker exec prairie-pg pg_isready -h 127.0.0.1 -U postgres; do sleep 1; done
docker exec prairie-pg createdb -U postgres prairie_test
./mvnw test
```

Start the service, then load the supplied files from a second terminal:

```bash
API_TOKENS="local-admin-token-for-testing:prairie-star:admin" ./mvnw spring-boot:run
```

```bash
API_TOKEN=local-admin-token-for-testing scripts/load.sh
```

Run `load.sh` again and every line reports `"added":0`. To load another server, set `BASE_URL`.

`API_TOKENS` is a comma-separated list of `token:tenant:role`. Tokens need at least 24 characters. An `admin` can do everything. A `reader` can look people up and log calls, but cannot load files, see rejected rows or open the status page. The database is set with `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER` and `DB_PASSWORD`. [render.yaml](render.yaml) deploys the service and its database to Render.

## API

| Endpoint | What it does |
|---|---|
| `POST /v1/ingest/members`, `POST /v1/ingest/claims` | Load an export file unchanged. Safe to repeat |
| `GET /v1/members/{id}` | One person, by opaque ID or any source ID they have had |
| `GET /v1/members?care_manager=&gap=&language=&cursor=&limit=` | Search. Every filter is optional |
| `GET /v1/care-managers/{name}/worklist?language=&offset=&limit=` | People to call, most urgent first, with the reasons for each rank |
| `POST /v1/members/{id}/outcomes` | Log a call. Needs an `Idempotency-Key` header |
| `GET /v1/members/{id}/merges` | Which IDs were joined or separated, and when |
| `GET /v1/reviews` | Pairs that may be the same person |
| `GET /v1/rejected` | Rows that could not be read, with the reason |
| `GET /admin` | Status page of counts. In a browser, use any username and an admin token as the password |

```bash
curl -X POST "$BASE_URL/v1/members/SYN-M-669113/outcomes" \
  -H "Authorization: Bearer $API_TOKEN" -H "Idempotency-Key: call-001" -H "Content-Type: application/json" \
  -d '{"outcome":"reached","occurred_at":"2026-12-20T10:00:00Z"}'
```

`outcome` is `reached`, `voicemail`, `no_answer` or `wrong_number`. Repeating a request returns the original answer with `Idempotency-Replayed: true`. Reusing the key for a different request returns 409.

## How it works

Every row is stored as it arrived, keyed by a hash of its content, so a repeated row changes nothing. The merged record is always rebuilt from the stored rows, which makes the result the same whatever order the files arrive in.

**Matching.** Two IDs merge only if last name, birth year, sex, phone and first name all agree, allowing for known nicknames. If the name and birth year agree but the phone or sex does not, the pair goes to `/v1/reviews`. Until it is settled, a revoked consent or a death on either record blocks calls to both.

**Merging.**
- The newest contact wins, by the time it happened. Gaps come from each ID's newest snapshot and are combined.
- Revoked consent stays revoked even if a later file says granted, because consent has no timestamp.
- The highest risk level is kept.

**Closing gaps.** A `closes_gap` claim with the same code, and a service date in the same year as the member list, closes the gap even when the claim is older than the list. A blood pressure (CBP) closure is also flagged for quality review, because a claim shows a visit and not a controlled reading.

**Call order.** Usable phone first, then risk level, number of open gaps, and longest since last contact. People who revoked consent, have died or have no open gaps are left out.

**Privacy.** The tenant comes only from the token and leads every query. Logs hold the route template, never the real path, body or member ID.

## Data issues found

| Issue | What the service does |
|---|---|
| 115 rows with 115 different IDs, but 3 people appear twice under nicknames (such as Paco and Francisco) | Merges them: 112 people |
| Paco's exam claim is filed under Francisco's ID only | Closes the gap for the merged person, so nobody calls about it |
| 4 pairs share a full name but differ in birth year and phone | Keeps them apart |
| 33 phone numbers appear on more than one row | Never matches on phone alone |
| 5 unusable phones: empty, `N/A`, `000-000-0000`, `5550100`, `(713) 555-01` | Flags them, ranks them last, never matches on them |
| 11 people whose last call was a wrong number | Keeps them on the list with a warning |
| 6 revoked and 42 unknown consents among the rows | Leaves out revoked. Unknown can be called, with a reminder to ask |
| 2 of the 3 merged pairs had different care managers | Gives the person one owner and flags the conflict |
| 4 of the 8 claims are informational only | Stores them, closes nothing |
| 4 claims arrived before the snapshot, though the file is described as arriving after it | Compares the service year, not the arrival date |
| The member list is dated 2026-12-15 | Shows its age on the status page |

These rules leave 104 people to call and 4 gaps closed. The tests check those numbers.

## Assumptions

- The care team agreed that a late claim still closes its gap, that unknown consent can be called, and that a duplicate is safer than a false merge.
- Hourly batches are fresh enough.
- Nobody is flagged as missing from a member list until all its pages have arrived. Their gaps stay open.
- A row with a bad value is set aside with a reason and the rest of the file loads. If that person has an older row, it stays in use, so rejected rows need checking.

## Cut, and known limits

- No worklist screen, live polling of the source API, queue, single sign-on or metrics endpoint.
- Reviews cannot be settled through the API. Correcting the source record settles them on the next load.
- There is no "stop calling me" outcome. Consent changes only through the export.
- Someone reached today can stay near the top of the list, because time since contact is the last tie-breaker.
- Tenants are kept apart by keys and queries, with tests, and not by Postgres row-level security.
- The nickname list is short and written by hand. A missing nickname leaves a duplicate.
- Speed at 5M records is unproven. On 500,000 made-up rows on a laptop, the call list and search queries each took under 10 ms in the database.

## Architecture note: 5M records per tenant

**Today** one service writes to one Postgres. Each page loads in one transaction, one at a time per tenant.

**Queue.** The ingest endpoint would save the file to object storage, queue it and return 202. Workers split it into rows, partitioned by tenant, last name and birth year. Merges never cross that group, so one worker owns each person and the tenant-wide lock goes away. Duplicate deliveries are harmless because raw rows are keyed by hash and people are rebuilt from them.

**Backpressure.** A fixed number of workers pull batches no larger than Postgres can commit, and the queue absorbs the rest. Past a set backlog, ingest returns 429 with `Retry-After`. Per-tenant limits stop one import starving the others. Rows that keep failing go to a dead-letter store, as `rejected_records` does now.

**Reads.** Tables are partitioned by tenant. Lookups and call lists use prebuilt rows and matching indexes, with a read replica if imports slow them.

**What the store gives up.** Postgres provides transactions and an index in exact call order, but writes do not spread easily across machines. Keeping every row makes merges repeatable and reversible, at the cost of storage and rebuild work. A queue also means the call list can trail an import by minutes, which hourly batches can accept. Logged calls stay synchronous, so a retry always finds the original.

**Cost** is mostly the database: raw history, indexes and the memory to cache them. Every export currently adds a full copy, because the hash includes the snapshot date. At 5M I would store unchanged rows once with a last-seen date, and move old versions to object storage.
