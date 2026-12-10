-- Canonical country-pack approval snapshots. Rollback before use: revert grant writers and
-- admission callers, drop the replaced functions, then drop country_pack_manifests.
-- Forward-only after use: retain approved evidence and restore code only through a new migration.

CREATE TABLE country_pack_manifests (
    id UUID PRIMARY KEY,
    bank_id UUID NOT NULL,
    establishment_id UUID NOT NULL,
    host_country CHAR(2) NOT NULL,
    mode TEXT NOT NULL CHECK (mode IN ('FOS', 'BRANCH')),
    offering_id UUID NOT NULL REFERENCES catalog_offerings(id),
    channel TEXT NOT NULL,
    customer_segment TEXT NOT NULL,
    digest TEXT NOT NULL UNIQUE CHECK (digest ~ '^[a-f0-9]{64}$'),
    snapshot TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    approved_by UUID,
    approved_at TIMESTAMPTZ,
    CHECK ((approved_by IS NULL AND approved_at IS NULL)
        OR (approved_by IS NOT NULL AND approved_by <> proposed_by AND approved_at IS NOT NULL))
);

CREATE FUNCTION preserve_approved_country_pack() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.approved_by IS NOT NULL THEN
        RAISE EXCEPTION 'approved country-pack snapshots are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_preserve_approved_country_pack BEFORE UPDATE OR DELETE ON country_pack_manifests
FOR EACH ROW EXECUTE FUNCTION preserve_approved_country_pack();

CREATE FUNCTION approved_country_pack_scope(
    p_bank UUID, p_establishment UUID, p_country TEXT, p_mode TEXT, p_offering UUID,
    p_channel TEXT, p_segment TEXT, p_digest TEXT
) RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
        SELECT 1 FROM country_pack_manifests
        WHERE digest = p_digest AND approved_by IS NOT NULL
            AND (bank_id, establishment_id, host_country::TEXT, mode, offering_id, channel, customer_segment)
                = (p_bank, p_establishment, p_country, p_mode, p_offering, p_channel, p_segment)
            AND snapshot IS NOT NULL AND snapshot <> ''
    );
$$;

CREATE FUNCTION approve_country_pack_manifest(p_id UUID, p_actor UUID)
RETURNS BOOLEAN LANGUAGE plpgsql AS $$
BEGIN
    UPDATE country_pack_manifests SET approved_by = p_actor, approved_at = clock_timestamp()
        WHERE id = p_id AND proposed_by <> p_actor AND approved_by IS NULL;
    RETURN FOUND;
END;
$$;

CREATE FUNCTION require_approved_country_pack_for_permit() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE g passport_grants%ROWTYPE;
BEGIN
    SELECT * INTO g FROM passport_grants WHERE id = NEW.grant_id;
    IF NOT FOUND OR NOT approved_country_pack_scope(g.bank_id, g.establishment_id, g.host_country::TEXT,
        g.mode, g.offering_id, g.channel, g.customer_segment, g.pack_set_digest)
    THEN
        RETURN NULL;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_require_approved_country_pack_for_permit BEFORE INSERT ON passport_account_permits
FOR EACH ROW EXECUTE FUNCTION require_approved_country_pack_for_permit();

CREATE OR REPLACE FUNCTION approve_passport_grant(p_grant UUID, p_actor UUID, p_reason TEXT)
RETURNS BOOLEAN LANGUAGE plpgsql AS $$
BEGIN
    UPDATE passport_grants g SET approved_by = p_actor, approved_at = clock_timestamp(), approval_reason = p_reason
        WHERE g.id = p_grant AND g.proposed_by <> p_actor AND g.approved_by IS NULL AND g.revoked_at IS NULL
            AND g.effective_until > clock_timestamp()
            AND approved_country_pack_scope(g.bank_id, g.establishment_id, g.host_country::TEXT, g.mode,
                g.offering_id, g.channel, g.customer_segment, g.pack_set_digest);
    RETURN FOUND;
END;
$$;
