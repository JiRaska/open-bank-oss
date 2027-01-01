-- SPDX-License-Identifier: Apache-2.0
-- Which loans keep the earlier, per-installment reference for the first debit of an untouched
-- installment. An earlier version debited under it without storing a repayment, so for a loan that
-- already exists the reference must not change. A loan booked from now on uses the repayment's own.
--
-- Marked per loan, not per installment: a rescheduled installment is a new row with the same number.
--
-- ADD COLUMN with DEFAULT TRUE marks the existing rows without an UPDATE (no table rewrite, no row
-- triggers); the default is then turned off for new rows. A pod of the previous version does not name
-- the column, so a loan it books gets FALSE; it stores every repayment before debiting, so that is safe.
--
-- Rollback: revert the service and keep the column; the previous version ignores it. A repayment already
-- stored keeps its own reference either way.
ALTER TABLE loan ADD COLUMN keeps_earlier_debit_reference BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE loan ALTER COLUMN keeps_earlier_debit_reference SET DEFAULT FALSE;
