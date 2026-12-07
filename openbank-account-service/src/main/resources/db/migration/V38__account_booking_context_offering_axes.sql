-- ADR-0394 D1/D6: the account booking context stops hard-coding one market.
--   * The operating model becomes reference data (HOME, FOS, BRANCH) referenced by FK instead of a
--     closed CHECK list; a new model is a row, not a migration.
--   * "The host differs from the bank entity's home" is evaluated against this deployment's home
--     country, held as reference data (ADR-0394 D3: one deployment per licensed entity), not a
--     literal. HOME requires host = home; a cross-border model requires host <> home.
--   * distribution_arrangement (reference data) and programme_id are added. Existing contexts get
--     DIRECT, provable because no other arrangement existed before this migration; programme_id
--     stays NULL, which means direct distribution, never "unknown".
--   * The booking context, now including both new columns, stays immutable (V37 semantics).
-- No tenant or entity column is added (ADR-0152).
--
-- Rollback note: forward-fix only (applied migrations are immutable). To revert in place: stop
-- passport writers; restore the V37 function body (four columns) and the V37 CHECK; drop
-- trg_account_booking_context_admissible and its function, the two FKs, the two new columns and the
-- three reference tables. Restoring the V37 CHECK fails if any row with mode HOME was written in the
-- meantime; such rows must be reconciled first.

CREATE TABLE booking_operating_model (
    code         TEXT PRIMARY KEY CHECK (code ~ '^[A-Z_]{2,32}$'),
    cross_border BOOLEAN NOT NULL
);
INSERT INTO booking_operating_model (code, cross_border) VALUES
    ('HOME', FALSE),
    ('FOS', TRUE),
    ('BRANCH', TRUE);

CREATE TABLE booking_distribution_arrangement (
    code TEXT PRIMARY KEY CHECK (code ~ '^[A-Z_]{2,32}$')
);
INSERT INTO booking_distribution_arrangement (code) VALUES
    ('DIRECT'), ('TIED_AGENT'), ('CREDIT_INTERMEDIARY'), ('EMBEDDED_PARTNER'), ('WHITE_LABEL');

-- This deployment's licensed entity home country: exactly one row. The seed is the home of the
-- entity this schema has served so far (the market V37 encoded); another entity's deployment
-- updates the row before writing booking contexts.
CREATE TABLE booking_entity_home (
    singleton    BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    home_country VARCHAR(2) NOT NULL CHECK (home_country ~ '^[A-Z]{2}$')
);
INSERT INTO booking_entity_home (home_country) VALUES ('CZ');

ALTER TABLE accounts
    ADD COLUMN booking_distribution_arrangement TEXT,
    ADD COLUMN booking_programme_id UUID;

-- Backfill first: the V37 trigger compares only its four columns, so this UPDATE passes it.
UPDATE accounts SET booking_distribution_arrangement = 'DIRECT' WHERE booking_bank_id IS NOT NULL;

-- Now that every context carries an arrangement, the arrangement is immutable from the first write.
CREATE OR REPLACE FUNCTION preserve_account_booking_context() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.booking_bank_id, NEW.booking_establishment_id, NEW.booking_host_country, NEW.booking_mode,
        NEW.booking_distribution_arrangement, NEW.booking_programme_id)
        IS DISTINCT FROM (OLD.booking_bank_id, OLD.booking_establishment_id, OLD.booking_host_country,
        OLD.booking_mode, OLD.booking_distribution_arrangement, OLD.booking_programme_id) THEN
        RAISE EXCEPTION 'account booking context is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

ALTER TABLE accounts
    DROP CONSTRAINT chk_account_booking_context_whole,
    ADD CONSTRAINT chk_account_booking_context_whole CHECK (
        num_nonnulls(booking_bank_id, booking_establishment_id, booking_host_country, booking_mode,
                     booking_distribution_arrangement) IN (0, 5)
        AND (booking_programme_id IS NULL OR booking_bank_id IS NOT NULL)
        AND (booking_host_country IS NULL OR booking_host_country ~ '^[A-Z]{2}$')
    ),
    ADD CONSTRAINT fk_account_booking_operating_model
        FOREIGN KEY (booking_mode) REFERENCES booking_operating_model (code),
    ADD CONSTRAINT fk_account_booking_distribution_arrangement
        FOREIGN KEY (booking_distribution_arrangement) REFERENCES booking_distribution_arrangement (code);

-- Host-vs-home needs another table, so it is a trigger, not a CHECK. It runs on INSERT only:
-- the immutability trigger already refuses any later change to the context.
CREATE FUNCTION check_account_booking_context_admissible() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    home TEXT;
    crossing BOOLEAN;
BEGIN
    IF NEW.booking_bank_id IS NULL THEN
        RETURN NEW;
    END IF;
    SELECT home_country INTO home FROM booking_entity_home;
    IF home IS NULL THEN
        RAISE EXCEPTION 'account booking context refused: entity home country not configured'
            USING ERRCODE = '23514';
    END IF;
    SELECT cross_border INTO crossing FROM booking_operating_model WHERE code = NEW.booking_mode;
    IF crossing IS NULL THEN
        RETURN NEW; -- unknown model: the FK refuses it with its own message
    END IF;
    IF crossing AND NEW.booking_host_country = home THEN
        RAISE EXCEPTION 'account booking context refused: cross-border model % with host equal to home', NEW.booking_mode
            USING ERRCODE = '23514';
    END IF;
    IF NOT crossing AND NEW.booking_host_country <> home THEN
        RAISE EXCEPTION 'account booking context refused: model % requires host equal to home', NEW.booking_mode
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_account_booking_context_admissible BEFORE INSERT ON accounts
    FOR EACH ROW EXECUTE FUNCTION check_account_booking_context_admissible();
