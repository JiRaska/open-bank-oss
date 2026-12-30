-- SPDX-License-Identifier: Apache-2.0
-- Bank product decisions and references to verified document-service evidence.
-- Rollback: stop new intake and keep the decisions and receipts for audit.
-- Import only through separately authorized bank writers. No grants or defaults are seeded.
CREATE TABLE assignment_mandates (
    ceremony_id UUID PRIMARY KEY,
    business_id UUID NOT NULL,
    revision UUID NOT NULL UNIQUE,
    agreement_binding VARCHAR(64) NOT NULL CHECK (agreement_binding ~ '^[0-9a-f]{64}$'),
    document_id UUID NOT NULL UNIQUE,
    original_sha256 VARCHAR(64) NOT NULL CHECK (original_sha256 ~ '^[0-9a-f]{64}$'),
    rule_snapshot JSONB NOT NULL CHECK (jsonb_typeof(rule_snapshot) = 'object'),
    signers UUID[] NOT NULL,
    valid_from TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ NOT NULL,
    approved_count SMALLINT NOT NULL DEFAULT 0,
    revoked_at TIMESTAMPTZ,
    CHECK (isfinite(valid_from) AND isfinite(valid_until) AND valid_from < valid_until),
    CHECK (rule_snapshot ? 'principalPartyId' AND jsonb_typeof(rule_snapshot -> 'principalPartyId') = 'string'
           AND rule_snapshot ->> 'principalPartyId' = CAST(business_id AS text)),
    CHECK (array_ndims(signers) = 1 AND array_lower(signers, 1) = 1 AND cardinality(signers) BETWEEN 2 AND 16),
    CHECK (array_position(signers, NULL) IS NULL AND NOT business_id = ANY(signers)),
    CHECK ('00000000-0000-0000-0000-000000000000' NOT IN (business_id, ceremony_id, revision, document_id)),
    CHECK (NOT '00000000-0000-0000-0000-000000000000' = ANY(signers)),
    CHECK (approved_count BETWEEN 0 AND cardinality(signers)),
    UNIQUE (ceremony_id, business_id, revision, agreement_binding),
    UNIQUE (ceremony_id, document_id, original_sha256),
    CHECK (document_id NOT IN (ceremony_id, business_id, revision) AND NOT document_id = ANY(signers))
);

-- Only a bank reservation may define a signer-specific operation. The agreement is
-- stable for the ceremony, whereas the challenge and operation change for every signer.
CREATE TABLE assignment_signature_steps (
    ceremony_id UUID NOT NULL,
    business_id UUID NOT NULL,
    revision UUID NOT NULL,
    agreement_binding VARCHAR(64) NOT NULL,
    position_no SMALLINT NOT NULL CHECK (position_no BETWEEN 1 AND 16),
    signer_id UUID NOT NULL,
    challenge_id UUID NOT NULL UNIQUE CHECK (challenge_id <> '00000000-0000-0000-0000-000000000000'),
    operation_binding VARCHAR(64) NOT NULL UNIQUE CHECK (operation_binding ~ '^[0-9a-f]{64}$'),
    reserved_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (ceremony_id, position_no),
    UNIQUE (ceremony_id, signer_id),
    UNIQUE (ceremony_id, business_id, revision, operation_binding, position_no, signer_id, challenge_id),
    FOREIGN KEY (ceremony_id, business_id, revision, agreement_binding)
        REFERENCES assignment_mandates(ceremony_id, business_id, revision, agreement_binding),
    CHECK (operation_binding <> agreement_binding)
);

CREATE TABLE assignment_signature_receipts (
    ceremony_id UUID NOT NULL,
    business_id UUID NOT NULL,
    revision UUID NOT NULL,
    operation_binding VARCHAR(64) NOT NULL,
    position_no SMALLINT NOT NULL CHECK (position_no BETWEEN 1 AND 16),
    signer_id UUID NOT NULL,
    challenge_id UUID NOT NULL UNIQUE,
    document_receipt_id UUID NOT NULL UNIQUE,
    signed_at TIMESTAMPTZ NOT NULL,
    document_id UUID NOT NULL,
    original_sha256 VARCHAR(64) NOT NULL,
    signed_artifact_sha256 VARCHAR(64) NOT NULL UNIQUE CHECK (signed_artifact_sha256 ~ '^[0-9a-f]{64}$'),
    CHECK (signed_artifact_sha256 <> original_sha256),
    FOREIGN KEY (ceremony_id, document_id, original_sha256)
        REFERENCES assignment_mandates(ceremony_id, document_id, original_sha256),
    PRIMARY KEY (ceremony_id, position_no),
    UNIQUE (ceremony_id, signer_id),
    CHECK ('00000000-0000-0000-0000-000000000000' NOT IN (challenge_id, document_receipt_id)),
    FOREIGN KEY (ceremony_id, business_id, revision, operation_binding, position_no, signer_id, challenge_id)
        REFERENCES assignment_signature_steps(
            ceremony_id, business_id, revision, operation_binding, position_no, signer_id, challenge_id
        )
);

CREATE FUNCTION assignment_validate_roster() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.approved_count <> 0 OR NEW.revoked_at IS NOT NULL OR
       (SELECT count(DISTINCT member_id) FROM unnest(NEW.signers) member_id) <> cardinality(NEW.signers) THEN
        RAISE EXCEPTION 'Invalid assignment roster' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

-- Serialize with revocation. An ignored duplicate must never advance the cursor.
CREATE FUNCTION assignment_reserve_step() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM assignment_mandates
      WHERE ceremony_id = NEW.ceremony_id AND business_id = NEW.business_id AND revision = NEW.revision
        AND agreement_binding = NEW.agreement_binding AND revoked_at IS NULL
        AND approved_count = NEW.position_no - 1 AND signers[NEW.position_no] = NEW.signer_id
        AND (NEW.position_no = 1 OR NEW.reserved_at >= (
            SELECT prior.signed_at FROM assignment_signature_receipts prior
             WHERE prior.ceremony_id = NEW.ceremony_id AND prior.position_no = NEW.position_no - 1
        ))
        AND valid_from <= NEW.reserved_at AND NEW.reserved_at <= clock_timestamp()
        AND clock_timestamp() < valid_until
      FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Invalid assignment reservation' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION assignment_append_receipt() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    UPDATE assignment_mandates
       SET approved_count = NEW.position_no
     WHERE ceremony_id = NEW.ceremony_id AND business_id = NEW.business_id
       AND revision = NEW.revision
       AND EXISTS (
           SELECT 1 FROM assignment_signature_steps step
            WHERE step.ceremony_id = NEW.ceremony_id AND step.position_no = NEW.position_no
              AND step.operation_binding = NEW.operation_binding AND step.challenge_id = NEW.challenge_id
              AND step.signer_id = NEW.signer_id AND step.reserved_at <= NEW.signed_at
       )
       AND approved_count = NEW.position_no - 1 AND signers[NEW.position_no] = NEW.signer_id
       AND (NEW.position_no = 1 OR NEW.signed_at >= (
           SELECT prior.signed_at FROM assignment_signature_receipts prior
            WHERE prior.ceremony_id = NEW.ceremony_id AND prior.position_no = NEW.position_no - 1
       ))
       AND revoked_at IS NULL AND valid_from <= NEW.signed_at
       AND NEW.signed_at < valid_until AND NEW.signed_at <= clock_timestamp() AND clock_timestamp() < valid_until;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Assignment receipt refused' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

-- A cursor is a cache, never proof. Only a new immutable row for the next signer may advance it.
CREATE FUNCTION assignment_verify_progress() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.approved_count <> OLD.approved_count + 1 OR NOT EXISTS (
        SELECT 1 FROM assignment_signature_receipts proof
         WHERE proof.ceremony_id = OLD.ceremony_id AND proof.position_no = NEW.approved_count
           AND proof.signer_id = OLD.signers[NEW.approved_count]
    ) THEN
        RAISE EXCEPTION 'Assignment progress requires evidence' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION assignment_preserve_evidence() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Immutable assignment evidence' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER assignment_empty_prefix BEFORE INSERT ON assignment_mandates
    FOR EACH ROW EXECUTE FUNCTION assignment_validate_roster();
CREATE TRIGGER assignment_order AFTER INSERT ON assignment_signature_receipts
    FOR EACH ROW EXECUTE FUNCTION assignment_append_receipt();
CREATE TRIGGER assignment_no_receipt_changes BEFORE UPDATE OR DELETE ON assignment_signature_receipts
    FOR EACH ROW EXECUTE FUNCTION assignment_preserve_evidence();
CREATE TRIGGER assignment_evidenced_cursor BEFORE UPDATE OF approved_count ON assignment_mandates
    FOR EACH ROW EXECUTE FUNCTION assignment_verify_progress();
CREATE TRIGGER assignment_frozen BEFORE UPDATE OF ceremony_id, business_id, revision, agreement_binding,
    document_id, original_sha256, rule_snapshot, signers, valid_from, valid_until OR DELETE ON assignment_mandates
    FOR EACH ROW EXECUTE FUNCTION assignment_preserve_evidence();
CREATE TRIGGER assignment_no_reactivation BEFORE UPDATE OF revoked_at ON assignment_mandates
    FOR EACH ROW WHEN (OLD.revoked_at IS NOT NULL OR NEW.revoked_at IS NULL)
    EXECUTE FUNCTION assignment_preserve_evidence();
CREATE TRIGGER assignment_reserve BEFORE INSERT ON assignment_signature_steps
    FOR EACH ROW EXECUTE FUNCTION assignment_reserve_step();
CREATE TRIGGER assignment_step_frozen BEFORE UPDATE OR DELETE ON assignment_signature_steps
    FOR EACH ROW EXECUTE FUNCTION assignment_preserve_evidence();
-- TRUNCATE bypasses row triggers, so it needs its own statement-level guard.
CREATE TRIGGER assignment_no_mandate_truncate BEFORE TRUNCATE ON assignment_mandates
    FOR EACH STATEMENT EXECUTE FUNCTION assignment_preserve_evidence();
CREATE TRIGGER assignment_no_step_truncate BEFORE TRUNCATE ON assignment_signature_steps
    FOR EACH STATEMENT EXECUTE FUNCTION assignment_preserve_evidence();
CREATE TRIGGER assignment_no_receipt_truncate BEFORE TRUNCATE ON assignment_signature_receipts
    FOR EACH STATEMENT EXECUTE FUNCTION assignment_preserve_evidence();
REVOKE ALL ON assignment_mandates, assignment_signature_steps, assignment_signature_receipts FROM PUBLIC;
