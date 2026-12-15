-- Canonical signed country-pack approval snapshots.
-- Rollback: before any use, revert grant writers and admission callers, restore the original V17
-- approve_passport_grant, drop both new triggers, consume_passport_account_permit,
-- approve_country_pack_manifest, approved_country_pack_scope,
-- require_approved_country_pack_for_permit and preserve_approved_country_pack, then drop the table.
-- After use the migration is irreversible without losing approved evidence; retain the table and
-- restore code only through a new migration, or recover the database from a pre-V27 backup.

CREATE EXTENSION IF NOT EXISTS "pgcrypto";

CREATE TABLE country_pack_manifests (
    id UUID PRIMARY KEY,
    bank_id UUID NOT NULL,
    establishment_id UUID NOT NULL,
    host_country CHAR(2) NOT NULL,
    -- Passport mode is deployment configuration under ADR-0394, not a schema-level market list.
    mode TEXT NOT NULL,
    offering_id UUID NOT NULL REFERENCES catalog_offerings(id),
    channel TEXT NOT NULL,
    customer_segment TEXT NOT NULL,
    digest TEXT NOT NULL UNIQUE CHECK (digest ~ '^[a-f0-9]{64}$'),
    snapshot TEXT NOT NULL,
    -- Copied from the parsed envelope at insert; a pack only admits inside its own validity window.
    effective_from TIMESTAMPTZ NOT NULL,
    effective_until TIMESTAMPTZ,
    proposed_by UUID NOT NULL,
    approved_by UUID,
    approved_at TIMESTAMPTZ,
    -- Approval pins the exact UTF-8 bytes that the Kotlin checker reconstructed as canonical JCS.
    -- Admission recomputes this digest so a non-empty but altered/corrupt snapshot still fails closed.
    approved_snapshot_hash TEXT,
    CHECK ((approved_by IS NULL AND approved_at IS NULL AND approved_snapshot_hash IS NULL)
        OR (approved_by IS NOT NULL AND approved_by <> proposed_by AND approved_at IS NOT NULL
            AND approved_snapshot_hash ~ '^[a-f0-9]{64}$')),
    CHECK (effective_until IS NULL OR effective_until > effective_from)
);

CREATE FUNCTION preserve_approved_country_pack() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.approved_by IS NOT NULL OR TG_OP = 'DELETE' OR
        (NEW.id, NEW.bank_id, NEW.establishment_id, NEW.host_country, NEW.mode, NEW.offering_id,
            NEW.channel, NEW.customer_segment, NEW.digest, NEW.snapshot, NEW.proposed_by,
            NEW.effective_from, NEW.effective_until)
        IS DISTINCT FROM
        (OLD.id, OLD.bank_id, OLD.establishment_id, OLD.host_country, OLD.mode, OLD.offering_id,
            OLD.channel, OLD.customer_segment, OLD.digest, OLD.snapshot, OLD.proposed_by,
            OLD.effective_from, OLD.effective_until)
    THEN
        RAISE EXCEPTION 'country-pack snapshots and approved evidence are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_preserve_approved_country_pack BEFORE UPDATE OR DELETE ON country_pack_manifests
FOR EACH ROW EXECUTE FUNCTION preserve_approved_country_pack();

CREATE FUNCTION approved_country_pack_scope(
    p_bank UUID, p_establishment UUID, p_country TEXT, p_mode TEXT, p_offering UUID,
    p_channel TEXT, p_segment TEXT, p_digest TEXT, p_at TIMESTAMPTZ
) RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT 1 FROM country_pack_manifests
        WHERE digest = p_digest AND approved_by IS NOT NULL
            AND (bank_id, establishment_id, host_country::TEXT, mode, offering_id, channel, customer_segment)
                = (p_bank, p_establishment, p_country, p_mode, p_offering, p_channel, p_segment)
            AND snapshot IS NOT NULL AND snapshot <> ''
            AND approved_snapshot_hash = encode(public.digest(convert_to(snapshot, 'UTF8'), 'sha256'), 'hex')
            AND p_at IS NOT NULL AND effective_from <= p_at
            AND (effective_until IS NULL OR effective_until > p_at)
    );
$$;

CREATE FUNCTION approve_country_pack_manifest(
    p_id UUID, p_actor UUID, p_expected_digest TEXT, p_bank UUID, p_establishment UUID,
    p_country TEXT, p_mode TEXT, p_offering UUID, p_channel TEXT, p_segment TEXT
) RETURNS BOOLEAN LANGUAGE plpgsql AS $$
BEGIN
    UPDATE country_pack_manifests SET approved_by = p_actor, approved_at = clock_timestamp(),
        approved_snapshot_hash = encode(public.digest(convert_to(snapshot, 'UTF8'), 'sha256'), 'hex')
        WHERE id = p_id AND proposed_by <> p_actor AND approved_by IS NULL
            AND digest = p_expected_digest
            AND (bank_id, establishment_id, host_country::TEXT, mode, offering_id, channel, customer_segment)
                = (p_bank, p_establishment, p_country, p_mode, p_offering, p_channel, p_segment);
    RETURN FOUND;
END;
$$;

CREATE FUNCTION require_approved_country_pack_for_permit() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE g passport_grants%ROWTYPE;
BEGIN
    SELECT * INTO g FROM passport_grants WHERE id = NEW.grant_id;
    IF NOT FOUND OR NOT approved_country_pack_scope(g.bank_id, g.establishment_id, g.host_country::TEXT,
        g.mode, g.offering_id, g.channel, g.customer_segment, g.pack_set_digest, clock_timestamp())
    THEN
        RETURN NULL;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_require_approved_country_pack_for_permit BEFORE INSERT ON passport_account_permits
FOR EACH ROW EXECUTE FUNCTION require_approved_country_pack_for_permit();

-- V17 permits remain replayable exactly as before. A first consumption after V27 additionally
-- needs the approved pack while holding the same grant lock as revocation; no receipt is written
-- when that evidence is missing or does not match the grant scope.
CREATE OR REPLACE FUNCTION consume_passport_account_permit(
    p_permit UUID, p_operation TEXT, p_operation_id UUID, p_party UUID, p_revision UUID, p_binding TEXT
) RETURNS TIMESTAMPTZ LANGUAGE plpgsql AS $$
DECLARE
    grant_row passport_grants%ROWTYPE;
    permit_row passport_account_permits%ROWTYPE;
    at_time TIMESTAMPTZ;
BEGIN
    SELECT g.* INTO grant_row FROM passport_grants g
        JOIN passport_account_permits p ON p.grant_id = g.id WHERE p.id = p_permit FOR UPDATE OF g;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    SELECT * INTO STRICT permit_row FROM passport_account_permits WHERE id = p_permit;
    IF (permit_row.operation, permit_row.operation_id, permit_row.party_id,
        permit_row.product_revision_id, permit_row.binding_digest)
        IS DISTINCT FROM (p_operation, p_operation_id, p_party, p_revision, p_binding)
    THEN
        RETURN NULL;
    END IF;
    IF permit_row.consumed_at IS NOT NULL THEN
        RETURN permit_row.consumed_at;
    END IF;
    at_time := clock_timestamp();
    IF NOT approved_country_pack_scope(grant_row.bank_id, grant_row.establishment_id,
        grant_row.host_country::TEXT, grant_row.mode, grant_row.offering_id,
        grant_row.channel, grant_row.customer_segment, grant_row.pack_set_digest, at_time)
    THEN
        RETURN NULL;
    END IF;
    IF grant_row.approved_by IS NULL OR grant_row.revoked_at IS NOT NULL OR at_time < grant_row.effective_from
        OR at_time >= permit_row.expires_at OR NOT EXISTS (
            SELECT 1 FROM catalog_revisions
            WHERE id = permit_row.product_revision_id AND offering_id = grant_row.offering_id
                AND state = 'PUBLISHED' AND effective_from <= at_time
                AND (effective_to IS NULL OR effective_to > at_time)
        )
    THEN
        RETURN NULL;
    END IF;
    UPDATE passport_account_permits SET consumed_at = at_time WHERE id = p_permit;
    RETURN at_time;
END;
$$;

CREATE OR REPLACE FUNCTION approve_passport_grant(p_grant UUID, p_actor UUID, p_reason TEXT)
RETURNS BOOLEAN LANGUAGE plpgsql AS $$
BEGIN
    UPDATE passport_grants g SET approved_by = p_actor, approved_at = clock_timestamp(), approval_reason = p_reason
        WHERE g.id = p_grant AND g.proposed_by <> p_actor AND g.approved_by IS NULL AND g.revoked_at IS NULL
            AND g.effective_until > clock_timestamp()
            AND approved_country_pack_scope(g.bank_id, g.establishment_id, g.host_country::TEXT, g.mode,
                g.offering_id, g.channel, g.customer_segment, g.pack_set_digest,
                GREATEST(clock_timestamp(), g.effective_from));
    RETURN FOUND;
END;
$$;

-- Signed country-pack admission evidence (ADR-0394 D7). Cryptographic verification and exact
-- domain-registry resolution happen before insert and approval in CountryPackAdmission.
ALTER TABLE country_pack_manifests
    ADD COLUMN signature_key_id TEXT,
    ADD COLUMN signature_algorithm TEXT,
    ADD COLUMN signature_value TEXT,
    ADD COLUMN signing_input_profile TEXT,
    ADD COLUMN pack_references_verified BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE country_pack_manifests
    ADD CONSTRAINT country_pack_manifest_signature_required CHECK (
        signature_key_id IS NOT NULL AND signature_key_id <> ''
        AND signature_algorithm = 'Ed25519'
        AND signature_value ~ '^[A-Za-z0-9+/]{86}==$'
        AND signing_input_profile = 'governed-envelope-v1/envelope-hash'
    ) NOT VALID,
    ADD CONSTRAINT country_pack_manifest_registry_verified CHECK (pack_references_verified) NOT VALID;

CREATE OR REPLACE FUNCTION approved_country_pack_scope(
    p_bank UUID, p_establishment UUID, p_country TEXT, p_mode TEXT, p_offering UUID,
    p_channel TEXT, p_segment TEXT, p_digest TEXT, p_at TIMESTAMPTZ
) RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT 1 FROM country_pack_manifests
        WHERE digest = p_digest AND approved_by IS NOT NULL
            AND (bank_id, establishment_id, host_country::TEXT, mode, offering_id, channel, customer_segment)
                = (p_bank, p_establishment, p_country, p_mode, p_offering, p_channel, p_segment)
            AND snapshot IS NOT NULL AND snapshot <> ''
            AND approved_snapshot_hash = encode(public.digest(convert_to(snapshot, 'UTF8'), 'sha256'), 'hex')
            AND signature_key_id IS NOT NULL AND signature_key_id <> ''
            AND signature_algorithm = 'Ed25519'
            AND signature_value ~ '^[A-Za-z0-9+/]{86}==$'
            AND signing_input_profile = 'governed-envelope-v1/envelope-hash'
            AND pack_references_verified
            AND p_at IS NOT NULL AND effective_from <= p_at
            AND (effective_until IS NULL OR effective_until > p_at)
    );
$$;

CREATE OR REPLACE FUNCTION approve_country_pack_manifest(
    p_id UUID, p_actor UUID, p_expected_digest TEXT, p_bank UUID, p_establishment UUID,
    p_country TEXT, p_mode TEXT, p_offering UUID, p_channel TEXT, p_segment TEXT
) RETURNS BOOLEAN LANGUAGE plpgsql AS $$
BEGIN
    UPDATE country_pack_manifests SET approved_by = p_actor, approved_at = clock_timestamp(),
        approved_snapshot_hash = encode(public.digest(convert_to(snapshot, 'UTF8'), 'sha256'), 'hex')
        WHERE id = p_id AND proposed_by <> p_actor AND approved_by IS NULL
            AND digest = p_expected_digest
            AND (bank_id, establishment_id, host_country::TEXT, mode, offering_id, channel, customer_segment)
                = (p_bank, p_establishment, p_country, p_mode, p_offering, p_channel, p_segment)
            AND signature_key_id IS NOT NULL AND signature_key_id <> ''
            AND signature_algorithm = 'Ed25519'
            AND signature_value ~ '^[A-Za-z0-9+/]{86}==$'
            AND signing_input_profile = 'governed-envelope-v1/envelope-hash'
            AND pack_references_verified;
    RETURN FOUND;
END;
$$;
