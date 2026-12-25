-- An admin has checked who a member ID belongs to. near_key is the identity they confirmed,
-- so a later change of identity needs a new check.
CREATE TABLE identity_confirmations (
    tenant_id    text        NOT NULL,
    member_id    text        NOT NULL,
    near_key     text        NOT NULL,
    confirmed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, member_id)
);
