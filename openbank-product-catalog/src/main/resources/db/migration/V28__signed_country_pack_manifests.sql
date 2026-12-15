-- Signed country-pack admission evidence (ADR-0394 D7).
-- Cryptographic verification and exact domain-registry resolution happen before insert and approval in
-- CountryPackAdmission. SQL persists that verified evidence and refuses to admit unsigned legacy rows.
-- Rollback before approval: restore V27 approved_country_pack_scope and approve_country_pack_manifest,
-- drop the new CHECK constraints and columns. Approved evidence is irreversible except by database restore.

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
