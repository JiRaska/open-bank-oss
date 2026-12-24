-- SPDX-License-Identifier: Apache-2.0
-- #15759: refund of an unauthorised payment (Directive 2015/2366 Art. 73). The deadline is the end
-- of the business day after the customer reported the payment, not the 45-day resolution clock.
-- All columns stay NULL for other dispute types and for disputes opened before this migration:
-- a deadline is never invented for them.
ALTER TABLE disputes ADD COLUMN refund_status VARCHAR(24);
ALTER TABLE disputes ADD COLUMN refund_due_date DATE;
ALTER TABLE disputes ADD COLUMN refund_decided_by VARCHAR(255);
ALTER TABLE disputes ADD COLUMN refund_approved_by VARCHAR(255);
ALTER TABLE disputes ADD COLUMN refund_transaction_id UUID;
ALTER TABLE disputes ADD COLUMN refund_reason VARCHAR(255);

ALTER TABLE disputes ADD CONSTRAINT ck_disputes_refund_status CHECK (refund_status IN
    ('UNDECIDED', 'AWAITING_APPROVAL', 'REQUESTED', 'POSTED', 'REFUSED', 'MANUAL_DUE',
     'PAID_MANUALLY', 'NOT_DUE'));
ALTER TABLE disputes ADD CONSTRAINT ck_disputes_refund_pair
    CHECK ((refund_status IS NULL) = (refund_due_date IS NULL));
ALTER TABLE disputes ADD CONSTRAINT ck_disputes_refund_two_people
    CHECK (refund_approved_by IS NULL OR refund_approved_by <> refund_decided_by);

CREATE INDEX ix_disputes_refund_open ON disputes (refund_due_date)
    WHERE refund_status IN ('UNDECIDED', 'AWAITING_APPROVAL', 'REQUESTED', 'REFUSED', 'MANUAL_DUE');

-- Rollback: roll the application back only; older binaries ignore these columns. Drop them only
-- while no refund was decided: they are the evidence of who approved a refund and when it was due.
