-- Rollback before enabling the importer: drop factoring_party_links. After enrolment, retain
-- evidence and roll back the reader only. An absent link never authorizes matching on free text.
-- The customer master / onboarding process owns attestation, the console has no write method.
CREATE TABLE factoring_party_links (
    party_id UUID PRIMARY KEY,
    facility_id VARCHAR(36) UNIQUE REFERENCES factoring_facilities(id),
    debtor_ico VARCHAR(8) UNIQUE REFERENCES factoring_debtor_limits(debtor_ico),
    -- The signed onboarding case for the entity. A changed case withdraws the seller mapping.
    evidence_id UUID NOT NULL,
    evidence_version BIGINT NOT NULL CHECK (evidence_version >= 0),
    verified_at TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ NOT NULL CHECK (valid_until > verified_at),
    CHECK (facility_id IS NOT NULL OR debtor_ico IS NOT NULL)
);
