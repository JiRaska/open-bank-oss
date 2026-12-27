-- #19423: serves the dispatch age and count queries, which run every 30 seconds.
-- Separate from V17, so that V17's ACCESS EXCLUSIVE lock ends before the index is built. The build itself
-- takes a SHARE lock: reads continue, and writes wait while the few VALIDATED rows are indexed.
-- Rollback: DROP INDEX idx_sepa_validated_dispatch;
SET LOCAL lock_timeout = '5s';

CREATE INDEX idx_sepa_validated_dispatch ON sepa_payments (scheme_dispatched_at, updated_at)
    WHERE status = 'VALIDATED';
