-- The protected-account steps that need different people compare the verified token `sub` as well as
-- the username. These columns keep the `sub` next to each username, which stays for display and
-- comparison.
--
-- NULL = the step was not taken, or was recorded before this migration (or by an older replica). Not
-- backfilled: the `sub` behind a stored username cannot be established afterwards. The application
-- refuses to complete a decision that rests on such a step. Ways on: reject the proposal (also in
-- status OPENING when the approver has no `sub`), decline the withdrawal or reject the designation,
-- then take the step again; record the same court notice, or the same re-designation call, again.
-- Who recorded that notice or issued that call first is kept in the *_superseded_* columns and stays
-- excluded by username.
--
-- Rollback: additive only. Return to the earlier image with
-- QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true (set in a rollout of its own before this migration
-- runs) and keep the columns, the checks and the trigger: the values are evidence of who decided.
-- Locking: a catalogue change and one scan for the CHECKs; lock_timeout bounds the wait.
SET LOCAL lock_timeout = '5s';

ALTER TABLE protected_account_requests
    ADD COLUMN court_notice_recorded_by_sub VARCHAR(255),
    ADD COLUMN proposed_by_sub VARCHAR(255),
    ADD COLUMN approved_by_sub VARCHAR(255),
    ADD COLUMN withdrawal_requested_by_sub VARCHAR(255),
    ADD COLUMN withdrawal_confirmed_by_sub VARCHAR(255),
    ADD COLUMN redesignation_requested_by_sub VARCHAR(255),
    ADD COLUMN redesignation_designated_by_sub VARCHAR(255),
    ADD COLUMN redesignation_confirmed_by_sub VARCHAR(255),
    ADD COLUMN court_notice_superseded_recorded_by VARCHAR(255),
    ADD COLUMN redesignation_superseded_requested_by VARCHAR(255),
    ADD CONSTRAINT chk_protected_account_superseded_recorder CHECK (
        proposed_by <> court_notice_superseded_recorded_by
        AND approved_by <> court_notice_superseded_recorded_by
        AND withdrawal_requested_by <> court_notice_superseded_recorded_by
        AND withdrawal_confirmed_by <> court_notice_superseded_recorded_by),
    ADD CONSTRAINT chk_protected_account_superseded_caller CHECK (
        redesignation_confirmed_by <> redesignation_superseded_requested_by),
    -- The same pairs as the username checks of V39 and V44. A NULL side passes: the application, not
    -- the table, refuses a decision that rests on an unidentified step.
    ADD CONSTRAINT chk_protected_account_maker_sub CHECK (proposed_by_sub <> court_notice_recorded_by_sub),
    ADD CONSTRAINT chk_protected_account_checker_sub CHECK (
        approved_by_sub <> proposed_by_sub AND approved_by_sub <> court_notice_recorded_by_sub),
    ADD CONSTRAINT chk_protected_account_withdrawal_sub CHECK (
        withdrawal_requested_by_sub <> proposed_by_sub
        AND withdrawal_requested_by_sub <> court_notice_recorded_by_sub
        AND withdrawal_confirmed_by_sub <> withdrawal_requested_by_sub
        AND withdrawal_confirmed_by_sub <> proposed_by_sub
        AND withdrawal_confirmed_by_sub <> court_notice_recorded_by_sub),
    ADD CONSTRAINT chk_protected_account_redesignation_confirmer_sub CHECK (
        redesignation_confirmed_by_sub <> redesignation_designated_by_sub
        AND redesignation_confirmed_by_sub <> redesignation_requested_by_sub);

-- An older replica changes a username and leaves the `sub` of the previous person beside it. A `sub`
-- that did not change together with its username is cleared, so it never describes someone else.
-- The trigger cannot tell this from one renamed person who starts the next re-designation cycle. That
-- `sub` is cleared too, the confirmation is refused, and repeating the same call stores it.
CREATE FUNCTION protected_account_staff_subjects() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.court_notice_recorded_by IS DISTINCT FROM OLD.court_notice_recorded_by AND NEW.court_notice_recorded_by_sub IS NOT DISTINCT FROM OLD.court_notice_recorded_by_sub THEN
        NEW.court_notice_recorded_by_sub := NULL;
    END IF;
    IF NEW.proposed_by IS DISTINCT FROM OLD.proposed_by AND NEW.proposed_by_sub IS NOT DISTINCT FROM OLD.proposed_by_sub THEN
        NEW.proposed_by_sub := NULL;
    END IF;
    IF NEW.approved_by IS DISTINCT FROM OLD.approved_by AND NEW.approved_by_sub IS NOT DISTINCT FROM OLD.approved_by_sub THEN
        NEW.approved_by_sub := NULL;
    END IF;
    IF NEW.withdrawal_requested_by IS DISTINCT FROM OLD.withdrawal_requested_by AND NEW.withdrawal_requested_by_sub IS NOT DISTINCT FROM OLD.withdrawal_requested_by_sub THEN
        NEW.withdrawal_requested_by_sub := NULL;
    END IF;
    IF NEW.withdrawal_confirmed_by IS DISTINCT FROM OLD.withdrawal_confirmed_by AND NEW.withdrawal_confirmed_by_sub IS NOT DISTINCT FROM OLD.withdrawal_confirmed_by_sub THEN
        NEW.withdrawal_confirmed_by_sub := NULL;
    END IF;
    IF NEW.redesignation_requested_by IS DISTINCT FROM OLD.redesignation_requested_by AND NEW.redesignation_requested_by_sub IS NOT DISTINCT FROM OLD.redesignation_requested_by_sub THEN
        NEW.redesignation_requested_by_sub := NULL;
    END IF;
    IF NEW.redesignation_designated_by IS DISTINCT FROM OLD.redesignation_designated_by AND NEW.redesignation_designated_by_sub IS NOT DISTINCT FROM OLD.redesignation_designated_by_sub THEN
        NEW.redesignation_designated_by_sub := NULL;
    END IF;
    IF NEW.redesignation_confirmed_by IS DISTINCT FROM OLD.redesignation_confirmed_by AND NEW.redesignation_confirmed_by_sub IS NOT DISTINCT FROM OLD.redesignation_confirmed_by_sub THEN
        NEW.redesignation_confirmed_by_sub := NULL;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER protected_account_staff_subjects BEFORE UPDATE ON protected_account_requests
    FOR EACH ROW EXECUTE FUNCTION protected_account_staff_subjects();
