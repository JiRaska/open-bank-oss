-- #15016: which sca-service challenge was raised for which consent. The decision itself stays there.
-- Rollback: DROP TABLE consent_authorisation; consents still awaiting approval then need a new authorisation.
CREATE TABLE consent_authorisation (
    challenge_id UUID PRIMARY KEY,
    consent_id   UUID        NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX idx_consent_authorisation_consent ON consent_authorisation (consent_id, created_at);
