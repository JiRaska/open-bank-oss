-- SPDX-License-Identifier: Apache-2.0
-- Rollback: before adoption, drop the four new tables in reverse dependency order.
-- After adoption, retain signed history and use a forward migration to disable activation.
CREATE TABLE resilience_regime_packs (
    entity_id        VARCHAR(256) NOT NULL,
    establishment_id VARCHAR(256) NOT NULL,
    arrangement_id   VARCHAR(256) NOT NULL,
    regime_id        VARCHAR(256) NOT NULL,
    version          INTEGER NOT NULL CHECK (version > 0),
    content_hash     VARCHAR(64) NOT NULL CHECK (content_hash ~ '^[0-9a-f]{64}$'),
    envelope_hash    VARCHAR(64) NOT NULL CHECK (envelope_hash ~ '^[0-9a-f]{64}$'),
    artifact_json    TEXT NOT NULL,
    recorded_at      TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (entity_id, establishment_id, arrangement_id, regime_id, version),
    UNIQUE (entity_id, establishment_id, arrangement_id, regime_id, version, envelope_hash)
);

CREATE TABLE resilience_regime_activation_scopes (
    entity_id        VARCHAR(256) NOT NULL,
    establishment_id VARCHAR(256) NOT NULL,
    arrangement_id   VARCHAR(256) NOT NULL,
    regime_id        VARCHAR(256) NOT NULL,
    revision         BIGINT NOT NULL DEFAULT 0 CHECK (revision >= 0),
    PRIMARY KEY (entity_id, establishment_id, arrangement_id, regime_id)
);

CREATE TABLE resilience_regime_activations (
    id               UUID PRIMARY KEY,
    entity_id        VARCHAR(256) NOT NULL,
    establishment_id VARCHAR(256) NOT NULL,
    arrangement_id   VARCHAR(256) NOT NULL,
    regime_id        VARCHAR(256) NOT NULL,
    version          INTEGER NOT NULL,
    envelope_hash    VARCHAR(64) NOT NULL,
    scope_revision   BIGINT NOT NULL CHECK (scope_revision > 0),
    effective_from   TIMESTAMPTZ NOT NULL,
    effective_until  TIMESTAMPTZ,
    approval_ref     VARCHAR(256) NOT NULL,
    activated_by     VARCHAR(256) NOT NULL,
    recorded_at      TIMESTAMPTZ NOT NULL,
    CONSTRAINT resilience_activation_interval CHECK (effective_until IS NULL OR effective_until > effective_from),
    CONSTRAINT resilience_activation_scope FOREIGN KEY (entity_id, establishment_id, arrangement_id, regime_id)
        REFERENCES resilience_regime_activation_scopes(entity_id, establishment_id, arrangement_id, regime_id),
    CONSTRAINT resilience_activation_pack FOREIGN KEY (
        entity_id, establishment_id, arrangement_id, regime_id, version, envelope_hash
    ) REFERENCES resilience_regime_packs(
        entity_id, establishment_id, arrangement_id, regime_id, version, envelope_hash
    ),
    UNIQUE (entity_id, establishment_id, arrangement_id, regime_id, scope_revision)
);

CREATE INDEX resilience_regime_activations_scope_date_idx
    ON resilience_regime_activations(entity_id, establishment_id, arrangement_id, regime_id, effective_from);

CREATE TABLE resilience_regime_evaluations (
    id               UUID PRIMARY KEY,
    entity_id        VARCHAR(256) NOT NULL,
    establishment_id VARCHAR(256) NOT NULL,
    arrangement_id   VARCHAR(256) NOT NULL,
    snapshot_id      VARCHAR(256) NOT NULL,
    as_of            TIMESTAMPTZ NOT NULL,
    result_json      TEXT NOT NULL,
    recorded_at      TIMESTAMPTZ NOT NULL,
    UNIQUE (entity_id, establishment_id, arrangement_id, snapshot_id)
);

CREATE INDEX resilience_regime_evaluations_scope_page_idx
    ON resilience_regime_evaluations(entity_id, establishment_id, arrangement_id, recorded_at DESC, id DESC);
