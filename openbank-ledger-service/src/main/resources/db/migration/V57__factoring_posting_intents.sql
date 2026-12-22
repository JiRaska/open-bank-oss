-- SPDX-License-Identifier: Apache-2.0
-- Reserve the stable identity and posting date of a factoring journal before its future ledger fence.
-- This additive schema alone does not enforce posting intents or enable moving an accounting date.
-- Rollback: before any intent exists, the previous application may run with this additive table.
-- Once intents exist, retain the table as evidence; suspend factoring posting before a rollback to
-- a writer without the fence, and reconcile outstanding intents. Do not enable date moves until
-- all generic Factoring writers have migrated and retired, every writer enforces the intent fence,
-- and the previous writer version has fully drained.
CREATE TABLE ledger_factoring_posting_intents (
    idempotency_key VARCHAR(255) PRIMARY KEY CHECK (idempotency_key LIKE 'factoring:_%'),
    transaction_id UUID NOT NULL UNIQUE,
    fingerprint CHAR(64) NOT NULL CHECK (fingerprint ~ '^[0-9a-f]{64}$'),
    posting_date DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
