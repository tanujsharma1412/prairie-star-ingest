# Stage 2 build plan: ingest-and-merge service

Status: approved 2026-12-23. Java 21 on Render, one push per slice.
Scope: this folder only, one new public repo, branch `main`.

## What the data contains

| Finding | Consequence |
|---|---|
| 115 member rows, 115 distinct IDs, 3 pages (50/50/15) | Duplicates cannot be found by ID |
| 3 nickname pairs: Jon/Jonathan Ellsworth, Cliff/Clifford Mayfield, Paco/Francisco Saldana. Last name, birth year, sex and phone all agree | 112 golden records |
| The EED claim is filed under Francisco Saldana only | Without the merge, "Paco" gets called about an exam already done |
| 4 pairs share a full name but differ in birth year and phone (Curtis Montalvo, Francisco Cordova, Jonathan Brightman, Nadine Jefferies) | Must stay separate |
| 33 phone numbers are used by more than one row | Phone alone proves nothing |
| 5 unusable phones: empty, `N/A`, `000-000-0000`, `5550100`, `(713) 555-01` | Never used for matching; flagged |
| 11 rows last ended in `wrong_number` | Served, flagged for a phone check |
| 6 revoked, 42 unknown consent, 0 deceased | Revoked excluded, unknown served; deceased needs a test fixture |
| 4 claims say `closes_gap`; 4 are FLU/AWV `informational` | Only the first 4 change gaps |
| The claims file is described as "received since the list snapshot", but 4 rows were received before 2026-12-15 | Do not rely on that description |
| Snapshot is 2026-12-15; the scenario says 2026-12-21 | Use the file's date, expose data age |
| 2 of the 3 pairs have different care managers | One owner, conflict flagged, so nobody gets two calls |

## Approaches

- **A. Keep raw records, recompute the golden record from them (chosen).** Merge is a pure function of stored rows, so replay and arrival order cannot change the result. Costs extra storage and recompute.
- **B. Update the golden record in place.** Less storage, but late records and un-merging are hard to get right.
- **C. In-memory or SQLite.** Quickest, but outcomes may not survive a redeploy, and it says little about 5M rows.

Stack: Java 21, Spring Boot (current stable release, chosen when the project is generated), Maven wrapper, `JdbcClient` with plain SQL, Flyway, Postgres. No JPA and no queue in the code; the queue is covered in the architecture note.

Hosting: Render. One web service built from the Dockerfile and one Render Postgres in the same region. Free tier while building. Before submitting, move the web service to a paid instance: free ones sleep after 15 minutes, and a Spring Boot start on a small instance may add to the documented one-minute wake-up. The free database expires 30 days after creation. Database host, name, user and password are separate environment variables, because JDBC does not accept Render's `postgres://` URL as it is.

## Rules

**Idempotency.** Raw row key: tenant, source, record ID, content hash. Inserting an existing row does nothing.

**Same member ID, several versions.** Newest `last_contact_at` wins, then `snapshot_date`, then content hash as a fixed tie-break. The gap list comes from the newest snapshot.

**Matching across IDs.** Auto-merge only when last name, birth year, sex, valid phone and nickname-normalised first name all agree. Same last name, birth year and compatible first name but a different or unusable phone, or a different sex: review queue, no merge. While a pair awaits review, a block on either record blocks both.

**Merging.** Newest contact wins for contact fields; ties go to the lowest member ID. Phone: newest valid one. Gaps: union across the pair. Consent: revoked > unknown > granted. Revoked stays revoked even if a later export says granted, because consent has no timestamp. Any `deceased_date` is kept.

**Gap rule.** A `closes_gap` claim with a matching code and a service date in the snapshot's measure year closes the gap, even if older than the snapshot. It shows as `closed_by_claim`. CBP closures also carry `needs_quality_review`.

**Missing from export.** Flag only once every page of a newer snapshot has arrived. Gaps stay open.

**Call list.** Excluded: revoked, deceased, no open gaps. Order: usable phone first, then risk level, number of open gaps, longest since contact (never contacted first), ID. Each row says why it ranks where it does.

## API

| Endpoint | Notes |
|---|---|
| `POST /v1/ingest/members`, `POST /v1/ingest/claims` | Body is the export file unchanged. Admin only |
| `GET /v1/members/{id}` | Opaque ID or `SYN-M-…`. Every opaque ID keeps resolving after a merge, so bookmarks survive |
| `GET /v1/members?care_manager=&gap=&language=&cursor=` | Search and filter |
| `GET /v1/care-managers/{name}/worklist` | Prioritised list |
| `POST /v1/members/{id}/outcomes` | `Idempotency-Key` required. Same key and body: original response. Same key, different body: 409 |
| `GET /v1/reviews` | Unclear matches |
| `GET /healthz`, `GET /readyz` | Readiness checks the database |
| `GET /admin` | Counts and data age only, no member details |

Bearer tokens come from an environment variable and map to a tenant and role. The tenant never comes from a URL or body. `tenant_id` leads every primary key and index. Logs hold route template, status, duration, request ID and tenant, never paths, bodies or member IDs.

## Files

Under `src/main/java/com/prairiestar/ingest/`:

- `merge/`: `Normalizer`, `GoldenMerger`, `Prioritizer` and their records. Plain Java, no Spring, no database.
- `store/MemberStore.java`: all SQL. `store/IngestService.java`: the transaction that stores raw rows and recomputes affected golden records.
- `api/`: `IngestController`, `MemberController`, `OutcomeController`, `AdminController`, `ErrorHandler`.
- `web/TokenFilter.java`: token to tenant and role. `web/RequestLogFilter.java`: JSON logs without PHI.

Elsewhere:

- `src/main/resources/db/migration/V1__init.sql`: tables `raw_records`, `claims`, `member_links`, `golden_members`, `outcomes`, `match_reviews`, `rejected_records`, `merge_audit`, `ingest_pages`.
- `scripts/load.sh`, `data/*.json`: load the supplied files.
- `src/test/java/`: unit tests for `merge/`; API tests against a real Postgres (local install, service container in GitHub Actions).
- `Dockerfile` (multi-stage), `README.md`, `.gitignore`, `.github/workflows/test.yml`.

## Order of work, one push per slice

1. Health endpoints, Dockerfile, schema, tokens. **Deploy.**
2. Ingest, raw storage, merge, lookup. Load everything twice and compare. **Deploy.**
3. Claims, consent, prioritised list, filters.
4. Outcomes with safe retry.
5. Tenant isolation tests, PHI log test, admin view.
6. Review queue, missing-member flag, rejected records, merge audit.
7. README, architecture note (300 words maximum), final check of the live URL.

Slices 1-5 and 7 are the brief's core. If time runs short, cut from slice 6 and say so in the README.

## Acceptance checks on the supplied files

- 115 raw rows give 112 golden records. The 4 same-name pairs stay apart.
- 4 gaps closed. Saldana and Lomeli have none left.
- Call lists total 104 people: 112 minus 6 revoked minus 2 with no open gaps. 5 of the 104 are flagged for an unusable phone.
- Loading every file again, or in reverse order, gives identical golden content.
- The same outcome sent twice, including concurrently, stores one row.
- Tenant B gets 404 for tenant A's member.
- No name, phone or member ID appears in captured logs.

## Risks

- One ingest at a time per tenant (advisory lock). Fine at this size; the architecture note covers partitioned workers for 5M.
- The nickname list is short and hand-written. An unknown nickname leaves a duplicate, which is the safer error.
- Tenant isolation is enforced in queries and keys, not by Postgres row-level security. Goes on the cut list.
- p95 under 200ms at 5M records will not be proven unless the stretch load test happens. The README will say so.

## Cut list

Worklist UI, live polling of Orchard, a real queue, row-level security, single sign-on, 5M load test, merge/split decisions through the API.
