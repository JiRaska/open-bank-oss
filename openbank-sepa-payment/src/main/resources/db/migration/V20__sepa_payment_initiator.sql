-- ADR-0374 point 12: the person who created a payment takes no part in the decision on its hold.
--   initiated_by_account   login account that created the payment
--   initiator_person_id    that account's person id (token claim person_id), when it has one
-- Nullable, no default: metadata-only. No backfill. NULL means that no creator is stored, which is
-- also what an earlier release writes while both releases run. Immutable once written.
--
-- ROLLBACK: roll the code back first. The columns and the trigger can stay: an earlier release never
-- writes them. To remove them:
--   DROP TRIGGER trg_sepa_payment_initiator_guard ON sepa_payments;
--   DROP FUNCTION sepa_payment_initiator_guard();
--   ALTER TABLE sepa_payments DROP COLUMN initiator_person_id, DROP COLUMN initiated_by_account;
SET LOCAL lock_timeout = '5s';

ALTER TABLE sepa_payments
    ADD COLUMN initiated_by_account VARCHAR(255),
    ADD COLUMN initiator_person_id VARCHAR(255);

CREATE FUNCTION sepa_payment_initiator_guard() RETURNS trigger AS $$
BEGIN
    IF ROW(NEW.initiated_by_account, NEW.initiator_person_id)
       IS DISTINCT FROM ROW(OLD.initiated_by_account, OLD.initiator_person_id) THEN
        RAISE EXCEPTION 'the creator of a payment is immutable' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_sepa_payment_initiator_guard
    BEFORE UPDATE ON sepa_payments
    FOR EACH ROW EXECUTE FUNCTION sepa_payment_initiator_guard();
