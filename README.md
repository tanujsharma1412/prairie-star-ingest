# Prairie Star ingest-and-merge service

Care managers at a health plan phone members who are overdue for care, such as an eye exam. This service loads the plan's member and claims exports, works out which rows are the same person, and gives each care manager a list of who to call first. All data in this repo is synthetic.

It runs at https://prairie-star-ingest.onrender.com. `/healthz` and `/readyz` are open; everything else needs a token, which comes with the submission. The plan I approved before the code was written, including the options I turned down, is in [PLAN.md](PLAN.md).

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

Run `load.sh` a second time and every line should say `"added":0`. Set `BASE_URL` to load a different server.

`API_TOKENS` is a comma-separated list of `token:tenant:role`. Tokens need at least 24 characters. An `admin` can do everything. A `reader` can look people up and log calls, but can't load files, see rejected rows or open the status page. `FEEDS` sets which member feeds are accepted: `v1`, `v2` or `v1,v2` (the default). Database settings come from `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER` and `DB_PASSWORD`. [render.yaml](render.yaml) deploys the service and its database to Render.

## API

| Endpoint | What it does |
|---|---|
| `POST /v1/ingest/members`, `POST /v1/ingest/claims` | Load an export file unchanged. Members can be v1 or v2. Safe to repeat |
| `POST /v1/ingest/rebuild` | Merge everyone again from the stored rows and report what changed |
| `GET /v1/members/{id}` | One person, by opaque ID or any source ID they have had |
| `GET /v1/members?care_manager=&gap=&language=&flag=&cursor=&limit=` | Search. Every filter is optional |
| `GET /v1/care-managers/{name}/worklist?language=&offset=&limit=` | People to call, most urgent first, with the reasons for each rank |
| `POST /v1/members/{id}/outcomes` | Log a call. Needs an `Idempotency-Key` header |
| `GET /v1/members/{id}/merges` | Which IDs were joined or separated, and when |
| `POST /v1/members/{id}/identity-confirmation` | Put a held person back on the call list after checking who they are |
| `GET /v1/reviews` | Pairs that may be the same person |
| `GET /v1/rejected` | Rows that could not be read, with the reason |
| `GET /admin` | Status page of counts. In a browser, use any username and an admin token as the password |

```bash
curl -X POST "$BASE_URL/v1/members/SYN-M-669113/outcomes" \
  -H "Authorization: Bearer $API_TOKEN" -H "Idempotency-Key: call-001" -H "Content-Type: application/json" \
  -d '{"outcome":"reached","occurred_at":"2026-12-20T10:00:00Z"}'
```

`outcome` is `reached`, `voicemail`, `no_answer` or `wrong_number`. If you send the same request twice, you get the original answer back with `Idempotency-Replayed: true`. Using the same key for a different request returns 409.

## How it works

Every row is stored as it arrived, keyed by a hash of its content, so loading a file twice adds nothing. The merged record is rebuilt from those stored rows each time. That's why the result is the same whichever order the files arrive in.

**Matching.** Two IDs merge only if last name, birth year, sex, phone and first name all agree, allowing for known nicknames. If the name and birth year agree but the phone or sex doesn't, the pair goes to `/v1/reviews` for a person to decide. Until then, a revoked consent or a death on either record stops calls to both.

**Merging.** The most recent contact wins, going by when it happened and not when we heard about it. Gaps come from each ID's newest snapshot and are combined, and the higher risk level is kept. Once consent is revoked it stays revoked, even if a later file says granted, because the export doesn't say when consent changed.

**Closing gaps.** A `closes_gap` claim closes a gap if the code matches and the service date is in the same year as the member list. This works even when the claim is older than the list. Blood pressure (CBP) closures are also flagged for quality review, since a claim proves the visit but not that blood pressure was under control.

**Call order.** People with a usable phone come first, then it goes by risk level, number of open gaps, and longest since last contact. Anyone who revoked consent, has died or has no open gaps is left out.

**Privacy.** The tenant comes only from the token, and every query is limited to it. Logs record the route template (`/v1/members/{id}`) and leave out the real path, the body and member IDs.

## The move to Orchard's v2 feed

Both formats go to the same endpoint, which recognises v2 by its `schema_version`. A v2 record is converted to the v1 layout and stored with the original beside it. Unknown fields are kept and ignored. If consent isn't where the mapping says it should be, the record is set aside, so a moved field can't be read as "unknown".

**Which feed wins.** The newest source row does. v2 rows are dated by `source_updated_at`, v1 rows by the date of their list. An empty last contact in v2 doesn't erase a known one.

**IDs that changed identity.** Four IDs in the first v2 file also exist in v1, and all four now have a different name, birth year and phone. `SYN-M-233704`, for example, was Vernon Bautista and is now Harold Lindqvist. When both the last name and the birth year change, the service doesn't mix the two people's details. It holds that member off the call list until an admin confirms who they are, because discussing someone's care with the wrong person is worse than a late call. A revoked consent or a death under either name still blocks calls. `GET /v1/members?flag=identity_conflict` lists them. To release one:

```bash
curl -X POST "$BASE_URL/v1/members/SYN-M-354862/identity-confirmation" \
  -H "Authorization: Bearer $API_TOKEN" -H "Content-Type: application/json" \
  -d '{"last_name":"Okafor","birth_year":1956}'
```

**Result.** After the first v2 file there are 113 people, 101 of them to call. Before it there were 112 and 104. Two of the four conflicts would be off the list anyway, one through revoked consent and one through a death.

**Partial files.** We assume every v2 file holds changes only, since nobody has promised a full list. So v2 never marks anyone as missing, and once v1 stops the service can't tell when a member leaves the plan.

**Rollback.** Set `FEEDS=v1`. New v2 files are then refused, and everything already received stays, including revocations and deaths. Don't redeploy the older version: it has no hold, so it would put people with an identity conflict back on the call list.

## Data issues found

| What I found | What the service does |
|---|---|
| 115 rows with 115 different IDs, but 3 people appear twice under nicknames (such as Paco and Francisco) | Merges them, leaving 112 people |
| Paco's exam claim is filed under Francisco's ID only | Closes the gap on the merged record, so nobody calls about an exam that's done |
| 4 pairs share a full name but have different birth years and phones | Keeps them apart |
| 33 phone numbers appear on more than one row | Never matches on phone alone |
| 5 unusable phones: empty, `N/A`, `000-000-0000`, `5550100`, `(713) 555-01` | Flags them, ranks them last and never matches on them |
| 11 people's last call was a wrong number | Warns the care manager on the 9 who can still be called |
| 6 rows with revoked consent and 42 with unknown | Leaves out the revoked. Unknown can be called, with a reminder to ask |
| 2 of the 3 merged pairs had different care managers | Picks one owner and flags the conflict |
| 4 of the 8 claims are informational only | Stores them but closes nothing |
| 4 claims arrived before the snapshot, though the file is described as arriving after it | Goes by the year of service, not the arrival date |
| The member list is dated 2026-12-15 | Shows its age on the status page |

That leaves 104 people to call and 4 gaps closed from the v1 files. The tests check both numbers.

## Assumptions

The care team agreed three things with me: a late claim still closes its gap, people with unknown consent can be called, and a leftover duplicate is safer than merging two different people. They were also happy with hourly batches.

The rest is my call:

- Nobody is flagged as missing from a member list until all its pages have arrived. Their gaps stay open.
- A row with a bad value is set aside with a reason, and the rest of the file still loads. If that person has an older row, it stays in use, so someone needs to check the rejected rows.

## What I cut, and known limits

- I left out a worklist screen, live polling of the source API, a queue, single sign-on and a metrics endpoint.
- You can't settle a review through the API. Correct the source record and the next load settles it.
- There's no "stop calling me" outcome. Consent only changes through the export.
- Someone reached today can stay near the top of the list, because time since last contact is only a tie-breaker.
- Keys, queries and tests keep tenants apart. Postgres row-level security isn't set up.
- The nickname list is short and hand-written. A nickname that isn't on it leaves a duplicate.
- I haven't tested 5M records. With 500,000 made-up rows on a laptop, the call list and search queries each took under 10 ms in the database.

## Architecture note: 5M records per tenant

Today one service writes to one Postgres. Each page loads in its own transaction, and a tenant's pages load one at a time.

**Queue.** At 5M, the ingest endpoint would save the file to object storage, queue it and return 202. Workers would split it into rows, partitioned by tenant, last name and birth year. Merges never cross that group, so one worker owns each person and the tenant-wide lock can go. A message delivered twice does no harm, because raw rows are keyed by hash and people are rebuilt from them.

**Backpressure.** A fixed number of workers pull batches small enough for Postgres to commit, and the rest waits in the queue. Past a set backlog, ingest returns 429 with `Retry-After`. Per-tenant limits stop one big import starving everyone else. Rows that keep failing go to a dead-letter store, much like `rejected_records` today.

**Reads.** Lookups and call lists already read prebuilt rows through matching indexes. I'd partition tables by tenant and add a read replica if imports slow lookups down.

**What the store gives up.** Postgres gives us transactions and an index in exact call order, but its writes don't spread easily across machines. Keeping every row makes merges repeatable and reversible, and costs storage and rebuild time. With a queue, the call list can also trail an import by minutes, which is fine for hourly batches. Logged calls would stay synchronous, so a retry always finds the original.

**Cost** is mostly the database: raw history, indexes and the memory to cache them. Every export currently adds a full copy, because the hash includes the snapshot date. At 5M I'd store unchanged rows once with a last-seen date and move old versions to object storage.
