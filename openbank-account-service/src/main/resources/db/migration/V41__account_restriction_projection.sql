-- ADR-0397 D2 S1: complete revisioned snapshots and proof-of-absence watermark for standing.
-- Rollback: DROP TABLE account_restriction_projection; DROP TABLE account_restriction_watermark;
CREATE TABLE account_restriction_projection (
    restriction_id UUID PRIMARY KEY,
    scope_type VARCHAR(8) NOT NULL CHECK (scope_type IN ('PARTY', 'ACCOUNT', 'POCKET')),
    scope_id UUID NOT NULL,
    scope_currency CHAR(3),
    source VARCHAR(16) NOT NULL,
    legal_kind VARCHAR(20),
    representation_ref UUID,
    revision BIGINT NOT NULL CHECK (revision >= 1),
    disposition VARCHAR(8) NOT NULL CHECK (disposition IN ('PENDING', 'HOLD', 'RELEASE')),
    full_hold BOOLEAN NOT NULL,
    limited_amount NUMERIC(19,4),
    protected_amount NUMERIC(19,4),
    tipping_off VARCHAR(10) NOT NULL CHECK (tipping_off IN ('NONE', 'RESTRICTED')),
    content_sha256 CHAR(64) NOT NULL,
    watermark TIMESTAMPTZ NOT NULL,
    projected_at TIMESTAMPTZ NOT NULL,
    CHECK ((scope_type = 'POCKET') = (scope_currency IS NOT NULL)),
    CHECK ((source = 'LEGAL') = (legal_kind IS NOT NULL)),
    CHECK (disposition = 'HOLD' OR (NOT full_hold AND limited_amount IS NULL AND protected_amount IS NULL)),
    CHECK (disposition <> 'HOLD' OR full_hold OR limited_amount IS NOT NULL)
);

CREATE INDEX ix_account_restriction_projection_scope
    ON account_restriction_projection (scope_type, scope_id);

CREATE TABLE account_restriction_watermark (
    id BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (id),
    watermark TIMESTAMPTZ NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL
);
