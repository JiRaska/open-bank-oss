-- SPDX-License-Identifier: Apache-2.0
-- Rollback: stop intake and retain both guards and all evidence. Correct forward only.
-- A clock predicate in a locking SELECT or UPDATE can pass before a lock wait. An unchanged
-- tuple need not be requalified after the wait. Read the deadline under the mandate lock,
-- then test the database wall clock separately, even for an old but otherwise valid event.
CREATE FUNCTION assignment_recheck_deadline() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    deadline TIMESTAMPTZ;
BEGIN
    SELECT valid_until INTO deadline FROM assignment_mandates
      WHERE ceremony_id = NEW.ceremony_id AND revoked_at IS NULL
      FOR NO KEY UPDATE;
    IF NOT FOUND OR clock_timestamp() >= deadline THEN
        RAISE EXCEPTION 'Assignment mandate unavailable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

-- An AFTER check can still veto the whole statement, including assignment_order's cursor update.
-- Keep V68's actor, event time, immutable evidence and replay checks intact.
CREATE TRIGGER assignment_step_deadline AFTER INSERT ON assignment_signature_steps
    FOR EACH ROW EXECUTE FUNCTION assignment_recheck_deadline();
CREATE TRIGGER assignment_receipt_deadline AFTER INSERT ON assignment_signature_receipts
    FOR EACH ROW EXECUTE FUNCTION assignment_recheck_deadline();
