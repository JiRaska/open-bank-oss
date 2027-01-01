-- ADR-0374 D3: serves the queries for open holds.
-- Separate from V21, so that V21's ACCESS EXCLUSIVE lock ends before the index is built. The build scans
-- the whole table, although no row matches yet. It takes a SHARE lock: reads continue, and writes wait
-- until it ends. lock_timeout limits only the wait for that lock.
-- Rollback: DROP INDEX idx_sepa_payments_held;
SET LOCAL lock_timeout = '5s';

CREATE INDEX idx_sepa_payments_held ON sepa_payments (held_at) WHERE status = 'HELD';
