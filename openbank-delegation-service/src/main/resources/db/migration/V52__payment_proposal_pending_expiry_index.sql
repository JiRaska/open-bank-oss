-- ADR-0383 D6: the proposal expiry sweep (PaymentProposalExpirySweepJob) asks every minute for the
-- PENDING proposals past expires_at. A partial index keeps that probe proportional to the open
-- proposals rather than the whole append-only table, which only ever grows (no DELETE, V38).
--
-- V52: main ends at V50 and an open PR claims V51 in this module (checked 2026-12-02), so 52 is the
-- next version above every claim.
--
-- Rollback: a new forward migration `DROP INDEX IF EXISTS idx_payment_proposals_pending_expiry;`.
-- Dropping it changes only the sweep's plan, never a result. Never edit this file once applied.

CREATE INDEX idx_payment_proposals_pending_expiry
    ON delegation_payment_proposals (expires_at, party_id)
    WHERE status = 'PENDING';
