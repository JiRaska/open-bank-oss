-- ADR-0401 D5 / ADR-0323: delegation-service's producer-side hash-linked audit chain.
-- PROVISIONAL version V61: renumber to the next free version above main just before arming.
-- Only the chain HEAD is new: the chained envelopes ride the existing delegation_outbox (one row per
-- link, routed to openbank.delegation.audit-chain), so there is no second outbox and no dispatcher
-- cutover. The head survives the purge of SENT outbox rows.
-- Rollback: stop writing audit links (revert the writer), keep the head row; never reset a producer.
CREATE TABLE delegation_audit_chain_head (
    producer TEXT PRIMARY KEY,
    seq BIGINT NOT NULL CHECK (seq >= 0),
    prev_hash CHAR(64) NOT NULL,
    hash CHAR(64) NOT NULL
);
