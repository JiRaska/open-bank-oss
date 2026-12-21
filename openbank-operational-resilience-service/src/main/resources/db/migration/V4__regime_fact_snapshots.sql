-- SPDX-License-Identifier: Apache-2.0
-- Rollback before use: drop snapshots; after adoption retain approved fact history.
CREATE TABLE resilience_regime_fact_snapshots (
    entity_id VARCHAR(256) NOT NULL,
    establishment_id VARCHAR(256) NOT NULL,
    arrangement_id VARCHAR(256) NOT NULL,
    snapshot_id VARCHAR(256) NOT NULL,
    as_of TIMESTAMPTZ NOT NULL,
    snapshot_json TEXT NOT NULL,
    content_hash VARCHAR(64) NOT NULL CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    signer_key_id VARCHAR(256) NOT NULL,
    signature_json TEXT NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (entity_id, establishment_id, arrangement_id, snapshot_id)
);
