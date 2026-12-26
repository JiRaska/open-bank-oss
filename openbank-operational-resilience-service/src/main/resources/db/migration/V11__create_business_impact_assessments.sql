-- Rollback: stop writers, retain the approved assessment and audit evidence, then drop the
-- BIA tables and trigger functions in reverse dependency order. A restore requires retained evidence.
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
    submitted_account VARCHAR(256),
    approved_by VARCHAR(256),
    approved_account VARCHAR(256),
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
    CHECK ((submitted_by IS NULL) = (submitted_account IS NULL)),
    CHECK (state <> 'DRAFT' OR submitted_by IS NULL),
    CHECK ((approved_by IS NULL) = (approved_at IS NULL)),
    CHECK ((approved_by IS NULL) = (approved_account IS NULL)),
    CHECK (state = 'DRAFT' OR
           (NULLIF(BTRIM(submitted_by), '') IS NOT NULL AND NULLIF(BTRIM(submitted_account), '') IS NOT NULL AND
            max_disruption_seconds IS NOT NULL AND
            recovery_time_seconds IS NOT NULL AND NULLIF(BTRIM(minimum_service), '') IS NOT NULL AND
            NULLIF(BTRIM(assumptions), '') IS NOT NULL AND NULLIF(BTRIM(graph_version), '') IS NOT NULL)),
    CHECK (state NOT IN ('APPROVED', 'SUPERSEDED') OR
           (NULLIF(BTRIM(approved_by), '') IS NOT NULL AND NULLIF(BTRIM(approved_account), '') IS NOT NULL AND
            approved_by <> submitted_by)),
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

-- Approved and submitted revisions are historical evidence. State transitions cannot rewrite their content.
CREATE FUNCTION resilience_bia_revision_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.state <> 'DRAFT' OR NEW.row_version <> 0 THEN
            RAISE EXCEPTION 'new BIA revision must be a draft';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN
        IF OLD.state <> 'DRAFT' THEN
            RAISE EXCEPTION 'submitted BIA revision cannot be deleted';
        END IF;
        RETURN OLD;
    END IF;
    IF (NEW.assessment_id,NEW.revision,NEW.function_id,NEW.entity_id,NEW.establishment_id,NEW.created_at)
        IS DISTINCT FROM
       (OLD.assessment_id,OLD.revision,OLD.function_id,OLD.entity_id,OLD.establishment_id,OLD.created_at)
       OR NEW.row_version <> OLD.row_version + 1 THEN
        RAISE EXCEPTION 'BIA identity is immutable and updates require the next revision token';
    END IF;
    IF OLD.state = 'DRAFT' AND NEW.state = 'DRAFT' THEN
        RETURN NEW;
    END IF;
    IF (NEW.owner_id,NEW.max_disruption_seconds,NEW.recovery_time_seconds,NEW.recovery_point_seconds,
        NEW.minimum_service,NEW.assumptions,NEW.graph_version)
        IS DISTINCT FROM
       (OLD.owner_id,OLD.max_disruption_seconds,OLD.recovery_time_seconds,OLD.recovery_point_seconds,
        OLD.minimum_service,OLD.assumptions,OLD.graph_version) THEN
        RAISE EXCEPTION 'BIA content is immutable on submission and after submission';
    END IF;
    IF OLD.state = 'DRAFT' AND NEW.state = 'SUBMITTED' THEN
        IF NOT EXISTS (SELECT 1 FROM resilience_bia_impact_bands
                       WHERE assessment_id=OLD.assessment_id AND revision=OLD.revision) THEN
            RAISE EXCEPTION 'BIA submission requires an impact curve';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.submitted_by,NEW.submitted_account) IS DISTINCT FROM (OLD.submitted_by,OLD.submitted_account) THEN
        RAISE EXCEPTION 'BIA submission identity is immutable';
    END IF;
    IF OLD.state = 'SUBMITTED' AND NEW.state = 'APPROVED' THEN
        RETURN NEW;
    END IF;
    IF OLD.state = 'APPROVED' AND NEW.state = 'SUPERSEDED'
       AND (NEW.approved_by,NEW.approved_account,NEW.approved_at)
           IS NOT DISTINCT FROM (OLD.approved_by,OLD.approved_account,OLD.approved_at) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'invalid BIA revision transition';
END;
$$;
CREATE TRIGGER resilience_bia_revision_immutable
    BEFORE INSERT OR UPDATE OR DELETE ON resilience_bia_revisions
    FOR EACH ROW EXECUTE FUNCTION resilience_bia_revision_guard();

-- A curve update shares the parent row lock with the submission transition, and advances its
-- optimistic token. A submitted or approved revision cannot acquire, lose or change impact bands.
CREATE FUNCTION resilience_bia_impact_band_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    parent_id UUID;
    parent_revision BIGINT;
BEGIN
    IF TG_OP = 'UPDATE' AND (NEW.assessment_id,NEW.revision) IS DISTINCT FROM (OLD.assessment_id,OLD.revision) THEN
        RAISE EXCEPTION 'BIA impact band cannot change parent revision';
    END IF;
    IF TG_OP = 'DELETE' THEN
        parent_id := OLD.assessment_id;
        parent_revision := OLD.revision;
    ELSE
        parent_id := NEW.assessment_id;
        parent_revision := NEW.revision;
    END IF;
    UPDATE resilience_bia_revisions SET row_version=row_version+1
    WHERE assessment_id=parent_id AND revision=parent_revision AND state='DRAFT';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'only draft BIA impact bands can change';
    END IF;
    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER resilience_bia_impact_band_immutable
    BEFORE INSERT OR UPDATE OR DELETE ON resilience_bia_impact_bands
    FOR EACH ROW EXECUTE FUNCTION resilience_bia_impact_band_guard();
