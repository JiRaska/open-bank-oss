-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- Rollback: stop calling the attestation and machine verification endpoints. Retain the append-only
-- attestations and inbox audit rows as evidence; dropping them would destroy legal review history.

CREATE TABLE legal_court_notice_attestation (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    receipt_id UUID NOT NULL REFERENCES legal_delivery_inbox (receipt_id),
    debtor_party_id UUID NOT NULL,
    actor_subject VARCHAR(255) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX legal_court_notice_attestation_receipt
    ON legal_court_notice_attestation (receipt_id, id DESC);

CREATE TRIGGER legal_court_notice_attestation_append_only
    BEFORE UPDATE OR DELETE ON legal_court_notice_attestation
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_court_notice_attestation_no_truncate
    BEFORE TRUNCATE ON legal_court_notice_attestation
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();

ALTER TABLE legal_inbox_audit DROP CONSTRAINT legal_inbox_audit_action_check;
ALTER TABLE legal_inbox_audit ADD CONSTRAINT legal_inbox_audit_action_check
    CHECK (action IN (
        'DOWNLOAD_MESSAGE', 'DOWNLOAD_DELIVERY', 'EXTRACT', 'READ_DRAFT', 'READ_RECEIPT',
        'ASSIGN', 'CLASSIFY', 'ATTEST_COURT_NOTICE'
    ));

ALTER TABLE legal_inbox_access_audit DROP CONSTRAINT legal_inbox_access_audit_action_check;
ALTER TABLE legal_inbox_access_audit ADD CONSTRAINT legal_inbox_access_audit_action_check
    CHECK (action IN ('LIST', 'ISDS_RUNS', 'REPLY_LIST', 'COURT_NOTICE_VERIFY'));
