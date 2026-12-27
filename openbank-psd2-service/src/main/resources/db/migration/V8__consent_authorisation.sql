-- #15016: every time a PSU is asked to approve a consent, and the sca-service challenge it raised. The
-- decision itself stays there. A row is written before the PSU is asked, and it counts towards the limits.
-- Rollback: DROP TABLE consent_authorisation; consents still awaiting approval then need a new
-- authorisation, and the requests of the last 24 hours are no longer counted.
CREATE TABLE consent_authorisation (
    id           UUID PRIMARY KEY,
    tpp_id       VARCHAR(512) NOT NULL,
    party_id     VARCHAR(64)  NOT NULL,
    -- Unknown while a new consent is being created.
    consent_id   UUID,
    challenge_id UUID,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp(),
    CHECK (challenge_id IS NULL OR consent_id IS NOT NULL)
);

CREATE INDEX idx_consent_authorisation_consent ON consent_authorisation (consent_id, created_at);
CREATE INDEX idx_consent_authorisation_limit ON consent_authorisation (tpp_id, party_id, created_at);
