-- Rollback: stop writers, retain the approved assessment and audit evidence, then drop the
-- three BIA tables in reverse dependency order. A restore requires the retained evidence.
CREATE TABLE resilience_business_functions (
    id UUID PRIMARY KEY,
    entity_id VARCHAR(256) NOT NULL,
    establishment_id VARCHAR(256) NOT NULL,
    name VARCHAR(256) NOT NULL,
    owner_id VARCHAR(256) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (id, entity_id, establishment_id)
);

CREATE TABLE resilience_bia_revisions (
    assessment_id UUID NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    function_id UUID NOT NULL,
    entity_id VARCHAR(256) NOT NULL,
    establishment_id VARCHAR(256) NOT NULL,
    owner_id VARCHAR(256) NOT NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'SUPERSEDED')),
    max_disruption_seconds BIGINT CHECK (max_disruption_seconds > 0),
    recovery_time_seconds BIGINT CHECK (recovery_time_seconds > 0),
    recovery_point_seconds BIGINT CHECK (recovery_point_seconds >= 0),
    minimum_service TEXT,
    assumptions TEXT,
    graph_version VARCHAR(256),
    submitted_by VARCHAR(256),
    approved_by VARCHAR(256),
    approved_at TIMESTAMPTZ,
    row_version BIGINT NOT NULL DEFAULT 0 CHECK (row_version >= 0),
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (assessment_id, revision),
    FOREIGN KEY (function_id, entity_id, establishment_id)
        REFERENCES resilience_business_functions (id, entity_id, establishment_id),
    CHECK ((max_disruption_seconds IS NULL AND recovery_time_seconds IS NULL AND
            recovery_point_seconds IS NULL AND minimum_service IS NULL) OR
           (max_disruption_seconds IS NOT NULL AND recovery_time_seconds IS NOT NULL AND
            NULLIF(BTRIM(minimum_service), '') IS NOT NULL)),
    CHECK (recovery_time_seconds IS NULL OR max_disruption_seconds IS NULL OR
           recovery_time_seconds <= max_disruption_seconds),
    CHECK ((approved_by IS NULL) = (approved_at IS NULL)),
    CHECK (state = 'DRAFT' OR
           (NULLIF(BTRIM(submitted_by), '') IS NOT NULL AND max_disruption_seconds IS NOT NULL AND
            recovery_time_seconds IS NOT NULL AND NULLIF(BTRIM(minimum_service), '') IS NOT NULL AND
            NULLIF(BTRIM(assumptions), '') IS NOT NULL AND NULLIF(BTRIM(graph_version), '') IS NOT NULL)),
    CHECK (state NOT IN ('APPROVED', 'SUPERSEDED') OR
           (NULLIF(BTRIM(approved_by), '') IS NOT NULL AND approved_by <> submitted_by)),
    CHECK (state NOT IN ('DRAFT', 'SUBMITTED') OR approved_by IS NULL)
);

CREATE UNIQUE INDEX resilience_one_approved_bia_per_function
    ON resilience_bia_revisions (function_id)
    WHERE state = 'APPROVED';

CREATE TABLE resilience_bia_impact_bands (
    assessment_id UUID NOT NULL,
    revision BIGINT NOT NULL,
    after_seconds BIGINT NOT NULL CHECK (after_seconds > 0),
    financial TEXT NOT NULL,
    customer TEXT NOT NULL,
    regulatory TEXT NOT NULL,
    operational TEXT NOT NULL,
    reputational TEXT NOT NULL,
    PRIMARY KEY (assessment_id, revision, after_seconds),
    FOREIGN KEY (assessment_id, revision) REFERENCES resilience_bia_revisions (assessment_id, revision)
);
