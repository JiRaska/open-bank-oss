-- Records whether a stored check's match list is incomplete (candidate search or reported list
-- bounded). Nullable without a default on purpose: NULL means "not recorded", so no existing row is
-- assigned a value.
--
-- Rollback: redeploy the previous version; the column may stay. To remove it:
--   ALTER TABLE sanctions_checks DROP COLUMN truncated;
-- Fail the migration rather than queue screening behind a long transaction.
SET LOCAL lock_timeout = '5s';

ALTER TABLE sanctions_checks ADD COLUMN IF NOT EXISTS truncated BOOLEAN;

-- Ongoing monitoring: the last sweep attempt, apart from the last completed sweep, and whether it
-- could not read every candidate. Both nullable; an earlier version ignores them.
ALTER TABLE sanctions_monitored_subjects ADD COLUMN IF NOT EXISTS sweep_attempted_at TIMESTAMPTZ;
ALTER TABLE sanctions_monitored_subjects ADD COLUMN IF NOT EXISTS sweep_incomplete_at TIMESTAMPTZ;
CREATE INDEX idx_sanctions_monitored_unswept_attempt
    ON sanctions_monitored_subjects (sweep_attempted_at NULLS FIRST, id)
    WHERE last_swept_at IS NULL;
CREATE INDEX idx_sanctions_monitored_incomplete
    ON sanctions_monitored_subjects (id)
    WHERE sweep_incomplete_at IS NOT NULL;
