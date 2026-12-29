-- SPDX-License-Identifier: Apache-2.0
-- #15759: refund of an unauthorised payment (Directive 2015/2366 Art. 73). The deadline is the end
-- of the business day after the customer reported the payment, not the 45-day resolution clock.
-- All columns stay NULL for other dispute types. Unauthorised disputes opened before this migration
-- get their refund from RefundDeadlineGauge, which knows the bank holidays that SQL does not: due
-- from the original report date, and REFUSED / DECIDED_BEFORE_REFUNDS when the claim was accepted.
ALTER TABLE disputes ADD COLUMN refund_status VARCHAR(24);
ALTER TABLE disputes ADD COLUMN refund_due_date DATE;
ALTER TABLE disputes ADD COLUMN refund_decided_by VARCHAR(255);
ALTER TABLE disputes ADD COLUMN refund_approved_by VARCHAR(255);
ALTER TABLE disputes ADD COLUMN refund_transaction_id UUID;
ALTER TABLE disputes ADD COLUMN refund_reason VARCHAR(255);
ALTER TABLE disputes ADD COLUMN refund_attempt INTEGER NOT NULL DEFAULT 0;
ALTER TABLE disputes ADD COLUMN refund_manual_reference VARCHAR(140);
ALTER TABLE disputes ADD COLUMN refund_manual_recorded_by VARCHAR(255);
ALTER TABLE disputes ADD COLUMN refund_manual_confirmed_by VARCHAR(255);
-- What the second person must have reviewed, and who may not be that person (a JSON array of names).
ALTER TABLE disputes ADD COLUMN refund_revision INTEGER NOT NULL DEFAULT 0;
ALTER TABLE disputes ADD COLUMN refund_changed_by TEXT;

ALTER TABLE disputes ADD CONSTRAINT ck_disputes_refund_status CHECK (refund_status IN
    ('UNDECIDED', 'AWAITING_APPROVAL', 'REQUESTED', 'POSTED', 'REFUSED', 'MANUAL_DUE',
     'MANUAL_UNCONFIRMED', 'PAID_MANUALLY', 'NOT_DUE'));
ALTER TABLE disputes ADD CONSTRAINT ck_disputes_refund_pair
    CHECK ((refund_status IS NULL) = (refund_due_date IS NULL));
ALTER TABLE disputes ADD CONSTRAINT ck_disputes_refund_two_people
    CHECK (refund_approved_by IS NULL OR refund_approved_by <> refund_decided_by);
ALTER TABLE disputes ADD CONSTRAINT ck_disputes_manual_refund_two_people
    CHECK (refund_status <> 'PAID_MANUALLY'
        OR (refund_manual_recorded_by IS NOT NULL AND refund_manual_confirmed_by IS NOT NULL
            AND refund_manual_recorded_by <> refund_manual_confirmed_by));

CREATE INDEX ix_disputes_refund_open ON disputes (refund_due_date)
    WHERE refund_status IN ('UNDECIDED', 'AWAITING_APPROVAL', 'REQUESTED', 'REFUSED', 'MANUAL_DUE',
                            'MANUAL_UNCONFIRMED');

-- Unauthorised disputes that still need a refund object; empty after the first run.
CREATE INDEX ix_disputes_refund_missing ON disputes (filing_date, id)
    WHERE dispute_type = 'UNAUTHORIZED' AND refund_status IS NULL;

-- Rollback: roll the application back only; older binaries ignore these columns. Drop them only
-- while no refund was decided: they are the evidence of who approved a refund and when it was due.
