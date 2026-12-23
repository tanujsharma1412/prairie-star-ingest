-- tenant_id leads every key and index so no lookup can cross plans by accident.

CREATE TABLE raw_records (
    tenant_id     text        NOT NULL,
    source        text        NOT NULL,
    member_id     text        NOT NULL,
    content_hash  text        NOT NULL, -- covers snapshot_date + payload
    snapshot_date date        NOT NULL,
    payload       jsonb       NOT NULL,
    received_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, source, member_id, content_hash)
);
CREATE INDEX raw_records_member ON raw_records (tenant_id, member_id);

-- The feed has no claim ID, so the content hash is the identity.
CREATE TABLE claims (
    tenant_id     text        NOT NULL,
    source        text        NOT NULL,
    content_hash  text        NOT NULL,
    member_id     text        NOT NULL,
    code          text        NOT NULL,
    service_date  date        NOT NULL,
    received_date date,
    note          text,
    received_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, source, content_hash)
);
CREATE INDEX claims_member ON claims (tenant_id, member_id);

-- link_id is the opaque ID used in URLs. It never changes, so bookmarks survive merges.
CREATE TABLE member_links (
    tenant_id text NOT NULL,
    member_id text NOT NULL,
    link_id   uuid NOT NULL DEFAULT gen_random_uuid(),
    golden_id uuid NOT NULL,
    match_key text,          -- all identity fields; NULL when the phone is unusable
    near_key  text NOT NULL, -- last name + birth year, used to find unclear matches
    PRIMARY KEY (tenant_id, member_id),
    UNIQUE (tenant_id, link_id)
);
CREATE INDEX member_links_golden ON member_links (tenant_id, golden_id);
CREATE INDEX member_links_match ON member_links (tenant_id, match_key);
CREATE INDEX member_links_near ON member_links (tenant_id, near_key);

CREATE TABLE golden_members (
    tenant_id            text        NOT NULL,
    golden_id            uuid        NOT NULL,
    member_ids           text[]      NOT NULL,
    first_name           text        NOT NULL,
    last_name            text        NOT NULL,
    sex                  text,
    birth_year           int         NOT NULL,
    preferred_language   text,
    phone                text,
    care_manager         text,
    risk_level           text,
    gaps                 jsonb       NOT NULL,
    open_gaps            text[]      NOT NULL,
    last_contact_at      timestamptz,
    last_contact_outcome text,
    outreach_consent     text        NOT NULL CHECK (outreach_consent IN ('granted', 'unknown', 'revoked')),
    deceased_date        date,
    flags                text[]      NOT NULL,
    exclusions           text[]      NOT NULL, -- empty means the member may be called
    phone_usable         boolean     NOT NULL,
    risk_rank            smallint    NOT NULL,
    snapshot_date        date        NOT NULL,
    updated_at           timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, golden_id)
);
CREATE INDEX golden_by_manager ON golden_members (tenant_id, care_manager, golden_id);
CREATE INDEX golden_worklist ON golden_members
    (tenant_id, care_manager, phone_usable DESC, risk_rank DESC, cardinality(open_gaps) DESC,
     last_contact_at ASC NULLS FIRST, golden_id)
    WHERE cardinality(exclusions) = 0;

CREATE TABLE outcomes (
    tenant_id       text        NOT NULL,
    idempotency_key text        NOT NULL,
    request_hash    text        NOT NULL,
    outcome_id      uuid        NOT NULL DEFAULT gen_random_uuid(),
    member_id       text        NOT NULL,
    outcome         text        NOT NULL,
    occurred_at     timestamptz NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, idempotency_key)
);
CREATE INDEX outcomes_member ON outcomes (tenant_id, member_id);

CREATE TABLE ingest_pages (
    tenant_id     text        NOT NULL,
    source        text        NOT NULL,
    snapshot_date date        NOT NULL,
    page          int         NOT NULL,
    total_pages   int         NOT NULL,
    received_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, source, snapshot_date, page)
);

CREATE TABLE match_reviews (
    tenant_id  text        NOT NULL,
    member_a   text        NOT NULL,
    member_b   text        NOT NULL,
    reason     text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, member_a, member_b),
    CHECK (member_a < member_b)
);

CREATE TABLE rejected_records (
    tenant_id    text        NOT NULL,
    source       text        NOT NULL,
    kind         text        NOT NULL,
    content_hash text        NOT NULL,
    reason       text        NOT NULL,
    payload      jsonb       NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, source, kind, content_hash)
);

CREATE TABLE merge_audit (
    audit_id   bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  text        NOT NULL,
    golden_id  uuid        NOT NULL,
    member_ids text[]      NOT NULL,
    action     text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX merge_audit_golden ON merge_audit (tenant_id, golden_id);
