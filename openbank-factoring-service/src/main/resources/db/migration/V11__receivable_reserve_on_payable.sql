-- SPDX-License-Identifier: Apache-2.0
-- Records where a receivable's retained reserve was posted (#20341). Existing rows stay FALSE:
-- their reserve sits on deposit control, so no operation may debit the reserve payable for them.
-- Rollback note: the column is additive and ignored by the previous image; leave it in place.
-- Dropping it loses which receivables hold their reserve on the payable.
ALTER TABLE factoring_receivables ADD COLUMN reserve_on_payable BOOLEAN NOT NULL DEFAULT FALSE;
