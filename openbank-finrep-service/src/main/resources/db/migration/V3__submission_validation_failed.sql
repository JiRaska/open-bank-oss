-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- VALIDATION_FAILED: a package attempt the XBRL-CSV preflight blocked is now recorded on the
-- submission row (state, the failed rule ids + messages as a JSON array, who and when) instead of
-- leaving no trace beyond a 409. The state is not terminal: the same revision is packaged again
-- (VALIDATION_FAILED -> PACKAGED); the last failure stays on the row as history.
--
-- 'VALIDATION_FAILED' is 17 characters, so state widens from VARCHAR(16).
--
-- Rollback: only while no row is VALIDATION_FAILED (move any back to DRAFT first) —
--   ALTER TABLE finrep_submission DROP CONSTRAINT finrep_submission_state_check;
--   ALTER TABLE finrep_submission ADD CONSTRAINT finrep_submission_state_check CHECK (state IN
--     ('DRAFT','PACKAGED','APPROVED','SUBMITTING','OUTCOME_UNKNOWN','SUBMITTED','ACKNOWLEDGED','REJECTED'));
--   ALTER TABLE finrep_submission DROP COLUMN validation_failures, DROP COLUMN validation_failed_by,
--     DROP COLUMN validation_failed_at;
--   (state may stay VARCHAR(32); narrowing it back is not needed.)
ALTER TABLE finrep_submission ALTER COLUMN state TYPE VARCHAR(32);

ALTER TABLE finrep_submission DROP CONSTRAINT finrep_submission_state_check;
ALTER TABLE finrep_submission ADD CONSTRAINT finrep_submission_state_check CHECK (state IN
    ('DRAFT', 'VALIDATION_FAILED', 'PACKAGED', 'APPROVED', 'SUBMITTING', 'OUTCOME_UNKNOWN', 'SUBMITTED',
     'ACKNOWLEDGED', 'REJECTED'));

ALTER TABLE finrep_submission
    ADD COLUMN validation_failures  TEXT,
    ADD COLUMN validation_failed_by VARCHAR(255),
    ADD COLUMN validation_failed_at TIMESTAMPTZ;

ALTER TABLE finrep_submission ADD CONSTRAINT ck_finrep_submission_validation_failure
    CHECK ((validation_failures IS NULL) = (validation_failed_by IS NULL)
       AND (validation_failures IS NULL) = (validation_failed_at IS NULL));
