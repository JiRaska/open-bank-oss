CREATE TABLE factoring_facilities (
    id VARCHAR(36) PRIMARY KEY,
    seller_id VARCHAR(128) NOT NULL UNIQUE,
    credit_limit NUMERIC(19, 2) NOT NULL CHECK (credit_limit > 0),
    advance_rate NUMERIC(9, 8) NOT NULL CHECK (advance_rate > 0 AND advance_rate <= 1),
    fee_rate NUMERIC(9, 8) NOT NULL CHECK (fee_rate >= 0 AND fee_rate < 1),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE factoring_debtor_limits (
    debtor_ico VARCHAR(8) PRIMARY KEY CHECK (debtor_ico ~ '^[0-9]{8}$'),
    credit_limit NUMERIC(19, 2) NOT NULL CHECK (credit_limit > 0),
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE factoring_receivables (
    id VARCHAR(36) PRIMARY KEY,
    facility_id VARCHAR(36) NOT NULL REFERENCES factoring_facilities(id),
    seller_id VARCHAR(128) NOT NULL,
    debtor_ico VARCHAR(8) NOT NULL REFERENCES factoring_debtor_limits(debtor_ico),
    invoice_number VARCHAR(128) NOT NULL,
    original_value NUMERIC(19, 2) NOT NULL CHECK (original_value > 0),
    outstanding_value NUMERIC(19, 2) NOT NULL CHECK (outstanding_value >= 0),
    funded_amount NUMERIC(19, 2) NOT NULL CHECK (funded_amount >= 0),
    collected_amount NUMERIC(19, 2) NOT NULL CHECK (collected_amount >= 0),
    credited_amount NUMERIC(19, 2) NOT NULL CHECK (credited_amount >= 0),
    recourse_amount NUMERIC(19, 2) NOT NULL CHECK (recourse_amount >= 0),
    due_date DATE NOT NULL,
    status VARCHAR(20) NOT NULL,
    verified_by VARCHAR(128),
    approved_by VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT factoring_receivable_identity UNIQUE (seller_id, debtor_ico, invoice_number),
    CONSTRAINT factoring_receivable_checker CHECK (approved_by IS NULL OR approved_by <> verified_by)
);
CREATE INDEX factoring_receivable_debtor ON factoring_receivables (debtor_ico);
CREATE INDEX factoring_receivable_facility ON factoring_receivables (facility_id);

CREATE TABLE factoring_receipts (
    id VARCHAR(36) PRIMARY KEY,
    external_id VARCHAR(256) NOT NULL UNIQUE,
    amount NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    allocated_amount NUMERIC(19, 2) NOT NULL DEFAULT 0 CHECK (allocated_amount >= 0 AND allocated_amount <= amount),
    received_at TIMESTAMPTZ NOT NULL,
    version BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE factoring_allocations (
    id VARCHAR(36) PRIMARY KEY,
    receipt_id VARCHAR(36) NOT NULL REFERENCES factoring_receipts(id),
    receivable_id VARCHAR(36) NOT NULL REFERENCES factoring_receivables(id),
    amount NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (receipt_id, receivable_id)
);

CREATE TABLE factoring_events (
    id VARCHAR(36) PRIMARY KEY,
    aggregate_id VARCHAR(36) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    details TEXT NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX factoring_event_aggregate ON factoring_events (aggregate_id, occurred_at);

CREATE FUNCTION reject_factoring_event_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'factoring_events is append-only';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER factoring_events_append_only BEFORE UPDATE OR DELETE ON factoring_events
FOR EACH ROW EXECUTE FUNCTION reject_factoring_event_change();

CREATE TABLE factoring_idempotency_commands (
    command_key VARCHAR(256) PRIMARY KEY,
    request_hash VARCHAR(64) NOT NULL,
    result_ref VARCHAR(256),
    created_at TIMESTAMPTZ NOT NULL
);
