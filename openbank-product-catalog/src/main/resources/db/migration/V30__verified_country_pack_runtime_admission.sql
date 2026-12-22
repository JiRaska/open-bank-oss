-- Require fresh application verification of the exact persisted country-pack evidence.
-- CountryPackRuntimeGuard sets this digest-scoped capability with set_config(..., true) only after
-- canonical parsing, raw-hash, exact-scope, governed-digest, registry and Ed25519 verification.
-- Rollback: restore V29 approved_country_pack_scope; this does not weaken already-persisted evidence.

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
            AND current_setting('openbank.catalog.verified_country_pack', true) = p_digest
            AND p_at IS NOT NULL AND effective_from <= p_at
            AND (effective_until IS NULL OR effective_until > p_at)
    );
$$;
