-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
--
-- ADR-0352 §9 (account, SHADOW ONLY): AccountService.openAccount keeps deciding exactly as before and
-- writes nothing new. An asynchronous comparator enqueues committed, pinned accounts AFTER their opening
-- transaction, re-decides each with the onOpen hook of the pinned revision's product IR, and records the
-- outcome here. Additive only; nothing on the opening path reads or writes these tables.
-- Rollback: DROP TABLE account_product_shadow_input; DROP TRIGGER account_product_revision_ir_immutable
-- ON account_product_revision_ir; DROP FUNCTION forbid_account_revision_ir_mutation();
-- DROP TABLE account_product_revision_ir. The previous release neither writes nor reads them.

-- One row per committed opening awaiting (or past) comparison. No FK to accounts: the row is only read
-- back, and an account that vanished is recorded as such rather than blocking anything.
CREATE TABLE account_product_shadow_input (
    id               UUID PRIMARY KEY,
    account_id       UUID        NOT NULL,
    status           VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'CLAIMED', 'DONE')),
    attempts         INTEGER     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at  TIMESTAMPTZ NOT NULL,
    claimed_at       TIMESTAMPTZ,
    -- Fencing token of the current claim: a claimer whose lease was taken over can no longer write the row.
    claim_token      UUID,
    outcome          VARCHAR(64),
    -- The onOpen rule the outcome concerns (the diverging one, if any), so a divergence is readable.
    rule_id          VARCHAR(128),
    created_at       TIMESTAMPTZ NOT NULL,
    completed_at     TIMESTAMPTZ,
    CONSTRAINT ux_account_product_shadow_account UNIQUE (account_id)
);

-- Only open rows are ever claimed; DONE rows are purged by the scheduler after the retention period.
CREATE INDEX idx_account_product_shadow_input_open ON account_product_shadow_input (created_at)
    WHERE status IN ('PENDING', 'CLAIMED');
CREATE INDEX idx_account_product_shadow_input_done ON account_product_shadow_input (completed_at)
    WHERE status = 'DONE';

-- Account's own immutable copy of a pinned revision's product IR and its publish-path signature
-- (ADR-0352 §6). Only verified copies are stored; the account pin already says whether a revision has IR,
-- so a catalog answer without IR for an IR-pinned revision is a mismatch and is never stored.
CREATE TABLE account_product_revision_ir (
    revision_id      UUID PRIMARY KEY,
    has_ir           BOOLEAN     NOT NULL,
    revision_hash    CHAR(64)    CHECK (revision_hash ~ '^[0-9a-f]{64}$'),
    ir_json          TEXT,
    key_id           VARCHAR(128),
    algorithm        VARCHAR(64),
    signature        TEXT,
    product_code     VARCHAR(64),
    revision_number  BIGINT,
    ir_version       INTEGER,
    content_hash     CHAR(64),
    fetched_at       TIMESTAMPTZ NOT NULL,
    CHECK (has_ir OR (revision_hash IS NULL AND ir_json IS NULL AND signature IS NULL)),
    CHECK (NOT has_ir OR (revision_hash IS NOT NULL AND ir_json IS NOT NULL))
);

CREATE FUNCTION forbid_account_revision_ir_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'account product revision IR copies are immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER account_product_revision_ir_immutable
    BEFORE UPDATE OR DELETE ON account_product_revision_ir
    FOR EACH ROW EXECUTE FUNCTION forbid_account_revision_ir_mutation();
