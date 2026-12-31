-- ADR-0374 D5: what each payment holds of its account's daily payment limit.
--
-- RESERVED and CONFIRMED rows count towards the day of reserved_at; RELEASED rows do not. Every
-- reservation first locks its accounts row, so the sum and the insert are one step across replicas.
-- payment_id is the primary key: one payment can hold one reservation only. reserved_by is the payment
-- rail's own identity; only that rail can confirm or release the row.
--
-- Rollback: switch the payment-limit check off on every payment rail first, then
--   DROP TABLE account_payment_limit_reservations;
-- The day's used amounts are lost. No other table refers to this one.
CREATE TABLE account_payment_limit_reservations (
    payment_id  UUID PRIMARY KEY,
    account_id  UUID NOT NULL REFERENCES accounts(id),
    amount      NUMERIC(20, 6) NOT NULL,
    currency    CHAR(3) NOT NULL,
    reserved_by VARCHAR(255) NOT NULL,
    state       VARCHAR(20) NOT NULL,
    reserved_at TIMESTAMPTZ NOT NULL,
    settled_at  TIMESTAMPTZ,
    CONSTRAINT chk_payment_limit_amount_positive CHECK (amount > 0),
    CONSTRAINT chk_payment_limit_state CHECK (state IN ('RESERVED', 'CONFIRMED', 'RELEASED')),
    CONSTRAINT chk_payment_limit_settled_at CHECK ((state = 'RESERVED') = (settled_at IS NULL))
);

CREATE INDEX idx_payment_limit_account_day
    ON account_payment_limit_reservations (account_id, reserved_at);

-- Finds reservations that stay open.
CREATE INDEX idx_payment_limit_open
    ON account_payment_limit_reservations (reserved_at) WHERE state = 'RESERVED';
