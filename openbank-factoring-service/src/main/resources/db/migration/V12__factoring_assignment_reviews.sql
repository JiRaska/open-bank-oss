-- SPDX-License-Identifier: Apache-2.0
-- A bank decision concerns one immutable invoice assignment. No product right is seeded.
-- Rollback: stop new commands, retain proposals, approvals and withdrawals for reconciliation.
CREATE TABLE factoring_assignment_reviews (
    id UUID PRIMARY KEY,
    business_id UUID NOT NULL REFERENCES factoring_party_links(party_id),
    facility_id VARCHAR(36) NOT NULL REFERENCES factoring_facilities(id),
    request_id UUID NOT NULL,
    offer_id UUID NOT NULL,
    ceremony_id UUID NOT NULL UNIQUE,
    document_id UUID NOT NULL UNIQUE,
    authority_revision UUID NOT NULL UNIQUE,
    party_evidence UUID NOT NULL,
    evidence_version BIGINT NOT NULL CHECK (evidence_version >= 0),
    original_sha256 VARCHAR(64) NOT NULL CHECK (original_sha256 ~ '^[0-9a-f]{64}$'),
    agreement_binding VARCHAR(64) NOT NULL UNIQUE CHECK (agreement_binding ~ '^[0-9a-f]{64}$'),
    offer_until TIMESTAMPTZ NOT NULL,
    directory_revision UUID NOT NULL,
    legal_signers UUID[] NOT NULL,
    valid_until TIMESTAMPTZ NOT NULL,
    maker_account VARCHAR(128) NOT NULL,
    maker_id UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('PROPOSED', 'EXECUTED', 'REJECTED')),
    checker_account VARCHAR(128),
    checker_id UUID,
    decided_at TIMESTAMPTZ,
    reason_code VARCHAR(48),
    revoked_at TIMESTAMPTZ,
    CHECK (original_sha256 <> agreement_binding AND cardinality(legal_signers) BETWEEN 1 AND 16),
    CHECK (array_ndims(legal_signers) = 1 AND array_lower(legal_signers, 1) = 1 AND array_position(legal_signers, NULL) IS NULL),
    CHECK (NOT maker_id = ANY(legal_signers) AND NOT business_id = ANY(legal_signers)),
    CHECK ('00000000-0000-0000-0000-000000000000' NOT IN (
        id, business_id, request_id, offer_id, ceremony_id, document_id, authority_revision, party_evidence, directory_revision, maker_id
    )),
    CHECK (NOT '00000000-0000-0000-0000-000000000000' = ANY(legal_signers)),
    CHECK (isfinite(proposed_at) AND proposed_at < expires_at AND expires_at <= valid_until
        AND valid_until <= offer_until AND isfinite(offer_until)),
    CHECK (maker_account = btrim(maker_account) AND maker_account <> ''),
    CHECK ((status = 'PROPOSED' AND checker_account IS NULL AND checker_id IS NULL AND decided_at IS NULL AND reason_code IS NULL)
        OR (status IN ('REJECTED','EXECUTED') AND checker_account IS NOT NULL AND checker_id IS NOT NULL
            AND checker_account = btrim(checker_account) AND checker_account <> '' AND checker_account <> maker_account
            AND checker_id <> maker_id AND checker_id <> '00000000-0000-0000-0000-000000000000'
            AND NOT checker_id = ANY(legal_signers) AND decided_at IS NOT NULL AND proposed_at <= decided_at
            AND decided_at < expires_at AND reason_code IS NOT NULL AND
                ((status='EXECUTED' AND reason_code='ASSIGNMENT_CONFIRMED')
                OR (status='REJECTED' AND reason_code='ASSIGNMENT_REFUSED')))),
    CHECK (revoked_at IS NULL OR (status='EXECUTED' AND isfinite(revoked_at) AND revoked_at >= decided_at))
);

CREATE FUNCTION factoring_guard_assignment_review() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PROPOSED' OR NEW.revoked_at IS NOT NULL OR NEW.proposed_at > clock_timestamp()
            OR (SELECT count(DISTINCT member) FROM unnest(NEW.legal_signers) member) <> cardinality(NEW.legal_signers) THEN
            RAISE EXCEPTION 'Invalid assignment proposal' USING ERRCODE = '23514';
        END IF;
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.status = 'EXECUTED' AND OLD.revoked_at IS NULL AND NEW.revoked_at IS NOT NULL
            AND (to_jsonb(OLD) - 'revoked_at') = (to_jsonb(NEW) - 'revoked_at') THEN
            RETURN NEW;
        END IF;
        IF OLD.status <> 'PROPOSED' OR NEW.status = 'PROPOSED' OR NEW.revoked_at IS NOT NULL
            OR NEW.decided_at > clock_timestamp() OR clock_timestamp() >= NEW.expires_at THEN
            RAISE EXCEPTION 'Closed assignment review' USING ERRCODE = '23514';
        END IF;
        IF NEW.status = 'REJECTED' THEN RETURN NEW; END IF;
    ELSE
        RAISE EXCEPTION 'Retain the assignment audit trail' USING ERRCODE = '23514';
    END IF;
    PERFORM 1 FROM factoring_party_links link
      WHERE link.party_id = NEW.business_id AND link.facility_id = NEW.facility_id
        AND link.evidence_id = NEW.party_evidence AND link.evidence_version = NEW.evidence_version
        AND link.verified_at <= NEW.proposed_at AND link.valid_until >= NEW.valid_until
        AND clock_timestamp() < link.valid_until
      FOR SHARE;
    IF NOT FOUND OR clock_timestamp() >= NEW.expires_at THEN
        RAISE EXCEPTION 'Stale product decision' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION factoring_freeze_assignment_review() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Immutable factoring decision baseline' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER factoring_assignment_frozen BEFORE UPDATE OF
    id, business_id, facility_id, request_id, offer_id, ceremony_id, document_id,
    authority_revision, party_evidence, evidence_version, original_sha256, agreement_binding,
    offer_until, directory_revision, legal_signers, valid_until, maker_id, maker_account, proposed_at, expires_at
    ON factoring_assignment_reviews FOR EACH ROW EXECUTE FUNCTION factoring_freeze_assignment_review();
CREATE TRIGGER factoring_assignment_transition BEFORE INSERT OR UPDATE OR DELETE ON factoring_assignment_reviews
    FOR EACH ROW EXECUTE FUNCTION factoring_guard_assignment_review();
REVOKE ALL ON factoring_assignment_reviews FROM PUBLIC;
