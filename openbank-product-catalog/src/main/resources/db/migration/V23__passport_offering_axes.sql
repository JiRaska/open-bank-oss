-- ADR-0394 D6: fix the offering axes before more passport rows are written.
--
-- 1. Operating model and distribution arrangement become reference data with foreign keys,
--    replacing V17's `mode IN (...)` CHECK. Passport grants may only reference a cross-border
--    operating model: a composite FK to (code, cross_border) with the grant's own
--    cross_border pinned true, so no mode name appears in a CHECK.
-- 2. The home-country rule moves from a literal in V17's host_country CHECK to the grant itself:
--    each grant records the licensed entity's home_country and a column-to-column CHECK refuses
--    host_country = home_country. Chosen over Kotlin-only enforcement because grants are also
--    written by SQL (fixtures, operators, future importers) and the V17 rule was a database
--    invariant; dropping it to application code would weaken it. Chosen over a registry table
--    because ADR-0394 D3 gives each licensed entity its own deployment, so the home country is
--    deployment configuration (`openbank.catalog.home-country`) recorded on each row it governs,
--    and a CHECK cannot read another table. Defaults preserve the historical CZ/DIRECT writer
--    during mixed-version rollout. Require explicit writers before enabling another home country.
-- 3. Grants and permits gain nullable distribution_arrangement and programme_id. Null programme
--    means DIRECT distribution, never "unknown". A permit inherits both from its grant.
--
-- Backfill: every existing grant was admitted under V17's CHECK, whose only admissible home was
-- the one literal it excluded, and no arrangement other than DIRECT existed; both backfills are
-- therefore provable rather than assumed. The admission functions of V17-V22 read grants through
-- %ROWTYPE / SELECT * and compare only bank, establishment, host, mode and scope, so new columns
-- do not change their behaviour; they never depended on the dropped CHECKs.
--
-- Rollback note: before any grant with a new home country, arrangement or programme is written,
-- drop the permit inheritance and immutability triggers, restore preserve_passport_booking_scope from V22, drop
-- the new FKs/columns and the two reference tables, and re-add V17's two CHECKs. After such rows
-- exist, retain the rows and schema for reconciliation and audit. Only use the old writer in the
-- historical CZ/DIRECT deployment. Pause grant writes before rolling back elsewhere.

CREATE TABLE operating_models (
    code TEXT PRIMARY KEY CHECK (code ~ '^[A-Z_]{2,40}$'),
    cross_border BOOLEAN NOT NULL,
    description TEXT NOT NULL CHECK (btrim(description) <> ''),
    UNIQUE (code, cross_border)
);

INSERT INTO operating_models (code, cross_border, description) VALUES
    ('HOME', false, 'Licensed entity serving its own home country'),
    ('FOS', true, 'Freedom to provide services into a host country'),
    ('BRANCH', true, 'Branch establishment in a host country');

CREATE TABLE distribution_arrangements (
    code TEXT PRIMARY KEY CHECK (code ~ '^[A-Z_]{2,40}$'),
    description TEXT NOT NULL CHECK (btrim(description) <> '')
);

INSERT INTO distribution_arrangements (code, description) VALUES
    ('DIRECT', 'Sold by the licensed entity itself'),
    ('TIED_AGENT', 'Registered agent acting for the licensed entity'),
    ('CREDIT_INTERMEDIARY', 'Credit intermediary acting for the licensed entity'),
    ('EMBEDDED_PARTNER', 'Partner embedding the offering under the entity licence'),
    ('WHITE_LABEL', 'Partner brand naming the licensed entity as provider');

ALTER TABLE passport_grants
    ADD COLUMN home_country CHAR(2),
    ADD COLUMN cross_border BOOLEAN NOT NULL DEFAULT true CHECK (cross_border),
    ADD COLUMN distribution_arrangement TEXT REFERENCES distribution_arrangements(code),
    ADD COLUMN programme_id UUID,
    ADD CONSTRAINT passport_grants_programme_has_arrangement
        CHECK (programme_id IS NULL OR distribution_arrangement IS NOT NULL);

ALTER TABLE passport_account_permits
    ADD COLUMN distribution_arrangement TEXT REFERENCES distribution_arrangements(code),
    ADD COLUMN programme_id UUID;

-- Backfill before the immutability trigger below learns about the new columns.
UPDATE passport_grants SET home_country = 'CZ', distribution_arrangement = 'DIRECT';
UPDATE passport_account_permits p SET distribution_arrangement = g.distribution_arrangement,
    programme_id = g.programme_id
    FROM passport_grants g WHERE g.id = p.grant_id;

ALTER TABLE passport_grants
    ALTER COLUMN home_country SET NOT NULL,
    ALTER COLUMN home_country SET DEFAULT 'CZ',
    ALTER COLUMN distribution_arrangement SET DEFAULT 'DIRECT',
    ADD CONSTRAINT passport_grants_home_country_format CHECK (home_country ~ '^[A-Z]{2}$'),
    ADD CONSTRAINT passport_grants_host_differs_from_home CHECK (host_country <> home_country),
    DROP CONSTRAINT passport_grants_host_country_check,
    ADD CONSTRAINT passport_grants_host_country_format CHECK (host_country ~ '^[A-Z]{2}$'),
    DROP CONSTRAINT passport_grants_mode_check,
    ADD CONSTRAINT passport_grants_operating_model_fk
        FOREIGN KEY (mode, cross_border) REFERENCES operating_models(code, cross_border);

CREATE FUNCTION inherit_passport_permit_distribution() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    SELECT g.distribution_arrangement, g.programme_id INTO NEW.distribution_arrangement, NEW.programme_id
        FROM passport_grants g WHERE g.id = NEW.grant_id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_inherit_passport_permit_distribution BEFORE INSERT ON passport_account_permits
    FOR EACH ROW EXECUTE FUNCTION inherit_passport_permit_distribution();

-- Inheritance at insert is only half the rule: a permit's distribution must also never change after.
CREATE FUNCTION preserve_passport_permit_distribution() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.distribution_arrangement, NEW.programme_id)
       IS DISTINCT FROM (OLD.distribution_arrangement, OLD.programme_id) THEN
        RAISE EXCEPTION 'passport permit distribution is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_preserve_passport_permit_distribution BEFORE UPDATE ON passport_account_permits
    FOR EACH ROW EXECUTE FUNCTION preserve_passport_permit_distribution();

CREATE OR REPLACE FUNCTION preserve_passport_booking_scope() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.bank_id,NEW.establishment_id,NEW.host_country,NEW.mode,NEW.offering_id,
        NEW.channel,NEW.customer_segment,NEW.pack_set_digest,
        NEW.home_country,NEW.distribution_arrangement,NEW.programme_id)
       IS DISTINCT FROM (OLD.bank_id,OLD.establishment_id,OLD.host_country,OLD.mode,OLD.offering_id,
        OLD.channel,OLD.customer_segment,OLD.pack_set_digest,
        OLD.home_country,OLD.distribution_arrangement,OLD.programme_id) THEN
        RAISE EXCEPTION 'passport booking scope is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
