-- ADR-0392: provenance of the confirmed charge. Previously posted fees used the generic route.
-- Rollback: stop new typed intents and keep this provenance so compensations still follow their original.
ALTER TABLE assessed_fee
    ADD COLUMN ledger_protocol VARCHAR(16) NOT NULL DEFAULT 'LEGACY',
    ADD CONSTRAINT ck_assessed_fee_ledger_protocol CHECK (ledger_protocol IN ('LEGACY', 'TYPED'));
