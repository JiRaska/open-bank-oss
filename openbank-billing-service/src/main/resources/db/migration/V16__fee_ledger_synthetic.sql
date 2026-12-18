-- Keep the confirmed charge classification for reversals after the charge outbox has aged out.
-- Rollback: retain this column and a compatible worker while synthetic typed charges can be reversed.
ALTER TABLE assessed_fee
    ADD COLUMN ledger_synthetic BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_assessed_fee_ledger_synthetic CHECK (NOT ledger_synthetic OR ledger_protocol = 'TYPED');
