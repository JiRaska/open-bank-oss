-- SPDX-License-Identifier: Apache-2.0
-- ADR-0352 phase 3 (lending, SHADOW ONLY): lending keeps deciding every repayment split itself. Each
-- decision is also captured, with the repayment, for a background job that decides it again with the
-- signed product IR of the catalog revision the loan is pinned to. No repayment ever reads these tables.
--
-- Rollback: revert the service and keep the schema; the previous version ignores all of it. To remove it:
--   DROP TABLE lending_product_shadow_input;
--   DROP TABLE lending_product_revision_ir;
--   DROP FUNCTION forbid_lending_revision_ir_mutation();
-- Keep the pin columns. They cannot be filled in again: that would mean guessing the past.

-- What was known about the revision's signed IR at origination: SIGNED (the identity columns say which),
-- NONE (the revision was published without IR), INCOMPLETE (it carried an IR without a complete signed
-- identity), or NULL = unknown. Every existing row stays NULL.
ALTER TABLE loan_application
    ADD COLUMN catalog_ir_state           VARCHAR(16),
    ADD COLUMN catalog_ir_product_code    VARCHAR(128),
    ADD COLUMN catalog_ir_revision_number BIGINT,
    ADD COLUMN catalog_ir_version         INTEGER,
    ADD COLUMN catalog_ir_hash            VARCHAR(64),
    ADD CONSTRAINT chk_loan_application_ir_pin CHECK (
        (catalog_ir_state IS NOT DISTINCT FROM 'SIGNED' AND num_nulls(catalog_revision_id,
            catalog_ir_product_code, catalog_ir_revision_number, catalog_ir_version, catalog_ir_hash) = 0)
        OR ((catalog_ir_state IS NULL OR catalog_ir_state IN ('NONE', 'INCOMPLETE')) AND num_nonnulls(
            catalog_ir_product_code, catalog_ir_revision_number, catalog_ir_version, catalog_ir_hash) = 0)
    );

ALTER TABLE loan
    ADD COLUMN product_ir_state           VARCHAR(16),
    ADD COLUMN product_ir_product_code    VARCHAR(128),
    ADD COLUMN product_ir_revision_id     UUID,
    ADD COLUMN product_ir_revision_number BIGINT,
    ADD COLUMN product_ir_version         INTEGER,
    ADD COLUMN product_ir_hash            VARCHAR(64),
    ADD CONSTRAINT chk_loan_ir_pin CHECK (
        (product_ir_state IS NOT DISTINCT FROM 'SIGNED' AND num_nulls(product_ir_product_code,
            product_ir_revision_id, product_ir_revision_number, product_ir_version, product_ir_hash) = 0)
        OR ((product_ir_state IS NULL OR product_ir_state IN ('NONE', 'INCOMPLETE')) AND num_nonnulls(
            product_ir_product_code, product_ir_revision_id, product_ir_revision_number, product_ir_version,
            product_ir_hash) = 0)
    );

-- One repayment decision awaiting (or past) comparison. Few constraints on purpose: this insert commits
-- with the repayment, so a rule broken here would refuse the borrower's money.
CREATE TABLE lending_product_shadow_input (
    id                  UUID        PRIMARY KEY,
    -- No foreign key: a refusal is written after its transaction ended, and a key check would wait for
    -- whoever holds the loan's row lock by then.
    loan_id             UUID        NOT NULL,
    -- NULL = lending refused the amount, so there is no repayment.
    repayment_id        UUID        UNIQUE REFERENCES loan_repayment (id) ON DELETE CASCADE,
    source              VARCHAR(16) NOT NULL,
    -- The loan's pin, copied: SIGNED, NONE, INCOMPLETE or NULL = unknown.
    ir_state            VARCHAR(16),
    ir_product_code     VARCHAR(128),
    ir_revision_id      UUID,
    ir_revision_number  BIGINT,
    ir_version          INTEGER,
    ir_revision_hash    VARCHAR(64),
    business_date       DATE        NOT NULL,
    currency            VARCHAR(3)  NOT NULL,
    legacy_refused      BOOLEAN     NOT NULL,
    -- Erased together: at once when the two sides agree or can never be compared, else after retention.
    amount              NUMERIC(22, 4),
    -- Due per component BEFORE this repayment.
    due_fees            NUMERIC(22, 4),
    due_penalty         NUMERIC(22, 4),
    due_interest        NUMERIC(22, 4),
    due_principal       NUMERIC(22, 4),
    -- Lending's own split; NULL for a refusal.
    paid_fees           NUMERIC(22, 4),
    paid_penalty        NUMERIC(22, 4),
    paid_interest       NUMERIC(22, 4),
    paid_principal      NUMERIC(22, 4),
    status              VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'CLAIMED', 'DONE')),
    attempts            INTEGER     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at     TIMESTAMPTZ NOT NULL,
    claimed_at          TIMESTAMPTZ,
    -- Names one claim: a write lands only while the row still carries the token it was claimed with.
    claim_token         UUID,
    outcome             VARCHAR(64),
    rule_id             TEXT,
    diverged_components TEXT,
    created_at          TIMESTAMPTZ NOT NULL,
    completed_at        TIMESTAMPTZ
);
CREATE INDEX idx_lending_product_shadow_due ON lending_product_shadow_input (next_attempt_at)
    WHERE status <> 'DONE';
CREATE INDEX idx_lending_product_shadow_erasure ON lending_product_shadow_input (created_at)
    WHERE amount IS NOT NULL;
CREATE INDEX idx_lending_product_shadow_purge ON lending_product_shadow_input (completed_at)
    WHERE status = 'DONE';

-- Lending's own copy of a revision's signed IR, written only after its signature verified.
CREATE TABLE lending_product_revision_ir (
    revision_id      UUID         PRIMARY KEY,
    product_code     VARCHAR(128) NOT NULL,
    revision_number  BIGINT       NOT NULL,
    ir_version       INTEGER      NOT NULL,
    revision_hash    VARCHAR(64)  NOT NULL CHECK (revision_hash ~ '^[0-9a-f]{64}$'),
    ir_json          TEXT         NOT NULL,
    key_id           TEXT         NOT NULL,
    algorithm        TEXT         NOT NULL,
    signature        TEXT         NOT NULL,
    -- ADR-0403 D5: the ML-DSA-87 half of a dual-signed revision.
    ml_dsa_key_id    TEXT,
    ml_dsa_signature TEXT,
    fetched_at       TIMESTAMPTZ  NOT NULL,
    CHECK ((ml_dsa_key_id IS NULL) = (ml_dsa_signature IS NULL))
);

CREATE FUNCTION forbid_lending_revision_ir_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'lending product revision IR copies are immutable' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER lending_product_revision_ir_immutable BEFORE UPDATE OR DELETE ON lending_product_revision_ir
    FOR EACH ROW EXECUTE FUNCTION forbid_lending_revision_ir_mutation();
