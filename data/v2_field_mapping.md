# Orchard Health Systems — Member feed v2 (synthetic)

v1 is deprecated 2026-12-22 06:00 CT. Both versions may arrive until then.

## Envelope
v2 files are wrapped: `{ "schema_version": "2.0", "generated_at": ..., "records": [...] }`.
Each record carries `source_updated_at` (ISO-8601 UTC).

## Field mapping
| v1 | v2 |
|---|---|
| member_id | member_ref |
| first_name | name.given |
| last_name | name.family |
| sex | gender |
| birth_year | yob |
| preferred_language | lang |
| phone | contact.phone |
| care_manager | assigned_cm |
| risk_level | risk.tier_label |
| open_gaps | gaps[].measure |
| last_contact_at | last_touch.at |
| last_contact_outcome | last_touch.outcome |
| outreach_consent | contact.preferences.outreach |
| deceased_date | vital.deceased_on |

Values are unchanged unless noted. Unknown fields should be ignored, not rejected.

This data is synthetic. Do not use real patient, customer or employer data.