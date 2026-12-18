-- ADR-0392: bind a reviewed fee or a single reversal before attempting its journal.
-- posting_date is fixed for a charge. For a reversal without a journal it moves forward to the open
-- accounting day when the reserved day has closed; it never changes once the journal exists.
-- Rollback: disable the dedicated callers and keep this table and its uniqueness constraint.
-- Dropping the table after use would remove the replay and one-reversal ownership evidence.
CREATE TABLE ledger_billing_fee_intents (
    idempotency_key VARCHAR(255) PRIMARY KEY,
    fingerprint CHAR(64) NOT NULL,
    posting_date DATE NOT NULL,
    pocket_gl_id UUID NOT NULL,
    income_gl_id UUID NOT NULL,
    reversal_of_journal_id UUID UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (pocket_gl_id <> income_gl_id)
);
