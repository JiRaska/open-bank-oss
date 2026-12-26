-- SPDX-License-Identifier: Apache-2.0
-- #15759: refunds of unauthorised payments (Directive 2015/2366 Art. 73), one row per dispute.
-- The row is the durable inbox of dispute.remediation_requested AND the idempotency record: the
-- primary key makes a second refund for one dispute impossible, and the partial unique index makes
-- a second refund of one payment impossible, whatever dispute asks for it. A REFUSED row may be decided
-- again under the next attempt, after staff corrected the claim; no other row is.
CREATE TABLE dispute_refunds (
    dispute_id              UUID           NOT NULL,
    original_transaction_id UUID           NOT NULL,
    account_id              UUID           NOT NULL,
    full_refund             BOOLEAN        NOT NULL,
    amount                  NUMERIC(20, 6) NOT NULL,
    currency_code           VARCHAR(3)     NOT NULL,
    due_date                DATE           NOT NULL,
    maker_id                VARCHAR(255),
    checker_id              VARCHAR(255),
    attempt                 INTEGER        NOT NULL,
    status                  VARCHAR(16)    NOT NULL,
    refusal_reason          VARCHAR(48),
    refund_transaction_id   UUID,
    received_at             TIMESTAMPTZ    NOT NULL,
    updated_at              TIMESTAMPTZ    NOT NULL,
    CONSTRAINT pk_dispute_refunds PRIMARY KEY (dispute_id),
    CONSTRAINT ck_dispute_refunds_status
        CHECK (status IN ('RECEIVED', 'BOOKING', 'POSTED', 'REFUSED', 'MANUAL_DUE', 'PAID_MANUALLY')),
    CONSTRAINT ck_dispute_refunds_reason
        CHECK ((status IN ('REFUSED', 'MANUAL_DUE', 'PAID_MANUALLY')) = (refusal_reason IS NOT NULL)),
    CONSTRAINT ck_dispute_refunds_booking
        CHECK (status NOT IN ('BOOKING', 'POSTED') OR refund_transaction_id IS NOT NULL)
);

-- One live claim per payment, partial or full, so refunds can never add up to more than the payment.
-- Only REFUSED holds none. MANUAL_DUE holds one: the money is owed and a person is about to pay it.
CREATE UNIQUE INDEX ux_dispute_refunds_original
    ON dispute_refunds (original_transaction_id)
    WHERE status <> 'REFUSED';

CREATE INDEX ix_dispute_refunds_open
    ON dispute_refunds (received_at, dispute_id)
    WHERE status IN ('RECEIVED', 'BOOKING');

-- Rollback: set DISPUTE_REFUND_BOOKING_ENABLED=false and roll the application back; older binaries
-- never read this table. Drop it only while it is empty. Once a refund was booked, keep it: it is
-- what stops a replayed event from paying the same dispute twice.
