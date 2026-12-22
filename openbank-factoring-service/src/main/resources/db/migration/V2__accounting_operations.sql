-- SPDX-License-Identifier: Apache-2.0
-- Rollback note: drop factoring_accounting_operations and the new reference columns only after
-- the service is stopped. Never delete or compensate an already accepted ledger journal by DDL.
ALTER TABLE factoring_receivables ADD COLUMN funding_journal_id VARCHAR(36);
ALTER TABLE factoring_receivables ADD COLUMN funding_record_only_id VARCHAR(36);
ALTER TABLE factoring_allocations ADD COLUMN journal_id VARCHAR(36);
ALTER TABLE factoring_allocations ADD COLUMN record_only_id VARCHAR(36);

CREATE TABLE factoring_accounting_operations (
    id VARCHAR(36) PRIMARY KEY,
    kind VARCHAR(20) NOT NULL,
    aggregate_id VARCHAR(36) NOT NULL,
    receivable_id VARCHAR(36) NOT NULL,
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    actor VARCHAR(255) NOT NULL,
    entry_date DATE NOT NULL,
    transaction_id VARCHAR(36) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL UNIQUE,
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'POSTED', 'RECORDED', 'FAILED')),
    journal_id VARCHAR(36),
    record_only_id VARCHAR(36),
    failure VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (kind, aggregate_id)
);
CREATE INDEX idx_factoring_accounting_pending ON factoring_accounting_operations(status, created_at);
