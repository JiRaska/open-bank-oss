-- #15016: the retention job finds records past their period by time. It is off by default.
-- Rollback: DROP INDEX idx_payment_initiation_retention, idx_payment_initiation_open_age,
-- idx_ais_access_retention, idx_consent_authorisation_retention; the job then only becomes slower.
CREATE INDEX idx_payment_initiation_retention ON payment_initiation (touched_at)
    WHERE state IN ('SUBMITTED', 'REJECTED');
CREATE INDEX idx_payment_initiation_open_age ON payment_initiation (created_at)
    WHERE NOT (state IN ('SUBMITTED', 'REJECTED'));
CREATE INDEX idx_ais_access_retention ON ais_access (accessed_at);
CREATE INDEX idx_consent_authorisation_retention ON consent_authorisation (created_at);
