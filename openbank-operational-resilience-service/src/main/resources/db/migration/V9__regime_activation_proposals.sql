-- SPDX-License-Identifier: Apache-2.0
-- Rollback before use: drop proposals; once used, retain decisions and use a forward migration.
CREATE TABLE resilience_regime_activation_proposals (
    id UUID PRIMARY KEY,
    entity_id VARCHAR(256) NOT NULL,
    establishment_id VARCHAR(256) NOT NULL,
    arrangement_id VARCHAR(256) NOT NULL,
    regime_id VARCHAR(256) NOT NULL,
    idempotency_key VARCHAR(256) NOT NULL,
    revision INTEGER NOT NULL CHECK (revision > 0),
    proposal_json TEXT NOT NULL,
    UNIQUE (entity_id, establishment_id, arrangement_id, regime_id, idempotency_key)
);
