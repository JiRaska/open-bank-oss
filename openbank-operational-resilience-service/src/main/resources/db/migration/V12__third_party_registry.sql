-- Rollback: stop registry writers, export approved versions and their outbox evidence, then
-- drop the registry tables in reverse dependency order. A restore requires retained evidence.
CREATE TABLE resilience_providers (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 0 CHECK (row_version >= 0)
);

CREATE TABLE resilience_provider_revisions (
    provider_id UUID NOT NULL REFERENCES resilience_providers(id),
    revision BIGINT NOT NULL CHECK (revision > 0),
    legal_name VARCHAR(512) NOT NULL CHECK (length(btrim(legal_name)) > 0),
    party_id UUID,
    parent_provider_id UUID REFERENCES resilience_providers(id),
    effective_from TIMESTAMPTZ NOT NULL,
    effective_until TIMESTAMPTZ,
    evidence_reference VARCHAR(512) NOT NULL CHECK (length(btrim(evidence_reference)) > 0),
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (provider_id, revision),
    CHECK (parent_provider_id IS NULL OR parent_provider_id <> provider_id),
    CHECK (effective_until IS NULL OR effective_until > effective_from)
);

CREATE TABLE resilience_provider_identifiers (
    provider_id UUID NOT NULL,
    revision BIGINT NOT NULL,
    jurisdiction VARCHAR(64) NOT NULL CHECK (length(btrim(jurisdiction)) > 0),
    scheme VARCHAR(128) NOT NULL CHECK (length(btrim(scheme)) > 0),
    value VARCHAR(512) NOT NULL CHECK (length(btrim(value)) > 0),
    PRIMARY KEY (provider_id, revision, jurisdiction, scheme, value),
    FOREIGN KEY (provider_id, revision) REFERENCES resilience_provider_revisions(provider_id, revision)
);
CREATE INDEX resilience_provider_identity_lookup ON resilience_provider_identifiers(jurisdiction, scheme, value);

CREATE TABLE resilience_provider_aliases (
    provider_id UUID NOT NULL,
    revision BIGINT NOT NULL,
    alias VARCHAR(512) NOT NULL CHECK (length(btrim(alias)) > 0),
    PRIMARY KEY (provider_id, revision, alias),
    FOREIGN KEY (provider_id, revision) REFERENCES resilience_provider_revisions(provider_id, revision)
);

CREATE TABLE resilience_arrangements (
    id UUID PRIMARY KEY,
    entity_id VARCHAR(256) NOT NULL CHECK (length(btrim(entity_id)) > 0),
    establishment_id VARCHAR(256) NOT NULL CHECK (length(btrim(establishment_id)) > 0),
    created_at TIMESTAMPTZ NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 0 CHECK (row_version >= 0),
    UNIQUE (id, entity_id, establishment_id)
);

CREATE TABLE resilience_arrangement_revisions (
    arrangement_id UUID NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    entity_id VARCHAR(256) NOT NULL,
    establishment_id VARCHAR(256) NOT NULL,
    contracting_entity_id VARCHAR(256) NOT NULL CHECK (length(btrim(contracting_entity_id)) > 0),
    provider_id UUID NOT NULL REFERENCES resilience_providers(id),
    service_description TEXT NOT NULL CHECK (length(btrim(service_description)) > 0),
    service_kind VARCHAR(16) NOT NULL CHECK (service_kind IN ('ICT', 'NON_ICT', 'UNKNOWN')),
    outsourcing VARCHAR(32) NOT NULL CHECK (outsourcing IN ('OUTSOURCING', 'NOT_OUTSOURCING', 'UNKNOWN')),
    intra_group VARCHAR(16) NOT NULL CHECK (intra_group IN ('INTRA_GROUP', 'EXTERNAL', 'UNKNOWN')),
    owner_person_id VARCHAR(256) NOT NULL CHECK (length(btrim(owner_person_id)) > 0),
    effective_from TIMESTAMPTZ NOT NULL,
    effective_until TIMESTAMPTZ,
    evidence_reference VARCHAR(512) NOT NULL CHECK (length(btrim(evidence_reference)) > 0),
    state VARCHAR(16) NOT NULL CHECK (state IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'ACTIVE', 'TERMINATED')),
    submitted_by_person_id VARCHAR(256),
    submitted_account VARCHAR(256),
    approved_by_person_id VARCHAR(256),
    approved_account VARCHAR(256),
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (arrangement_id, revision),
    FOREIGN KEY (arrangement_id, entity_id, establishment_id)
        REFERENCES resilience_arrangements(id, entity_id, establishment_id),
    CHECK (effective_until IS NULL OR effective_until > effective_from),
    CHECK (state <> 'DRAFT' OR (submitted_by_person_id IS NULL AND submitted_account IS NULL)),
    CHECK (state = 'DRAFT' OR (NULLIF(btrim(submitted_by_person_id), '') IS NOT NULL AND
                                NULLIF(btrim(submitted_account), '') IS NOT NULL)),
    CHECK (state NOT IN ('APPROVED', 'ACTIVE', 'TERMINATED') OR
           (NULLIF(btrim(approved_by_person_id), '') IS NOT NULL AND NULLIF(btrim(approved_account), '') IS NOT NULL AND
            approved_by_person_id <> submitted_by_person_id AND service_kind <> 'UNKNOWN' AND
            outsourcing <> 'UNKNOWN' AND intra_group <> 'UNKNOWN')),
    CHECK (state NOT IN ('DRAFT', 'SUBMITTED') OR (approved_by_person_id IS NULL AND approved_account IS NULL))
);
CREATE UNIQUE INDEX resilience_one_active_arrangement_revision
    ON resilience_arrangement_revisions (arrangement_id) WHERE state = 'ACTIVE';
CREATE INDEX resilience_arrangements_scope ON resilience_arrangements(entity_id, establishment_id, id);

-- Enforces history integrity only; the application must still authorize each action and
-- commit the corresponding audit outbox event in the same transaction.
CREATE FUNCTION resilience_guard_arrangement_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.state <> 'DRAFT' THEN
            RAISE EXCEPTION 'arrangement revisions must start in DRAFT';
        END IF;
        RETURN NEW;
    ELSIF TG_OP = 'DELETE' THEN
        IF OLD.state <> 'DRAFT' THEN
            RAISE EXCEPTION 'submitted arrangement revisions cannot be deleted';
        END IF;
        RETURN OLD;
    END IF;

    IF OLD.state = 'DRAFT' AND NEW.state = 'DRAFT' THEN
        RETURN NEW;
    ELSIF OLD.state = 'DRAFT' AND NEW.state = 'SUBMITTED' AND
        (to_jsonb(OLD) - ARRAY['state', 'submitted_by_person_id', 'submitted_account']) =
        (to_jsonb(NEW) - ARRAY['state', 'submitted_by_person_id', 'submitted_account']) THEN
        RETURN NEW;
    ELSIF OLD.state = 'SUBMITTED' AND NEW.state = 'APPROVED' AND
        (to_jsonb(OLD) - ARRAY['state', 'approved_by_person_id', 'approved_account']) =
        (to_jsonb(NEW) - ARRAY['state', 'approved_by_person_id', 'approved_account']) THEN
        RETURN NEW;
    ELSIF ((OLD.state = 'APPROVED' AND NEW.state = 'ACTIVE') OR
           (OLD.state = 'ACTIVE' AND NEW.state = 'TERMINATED')) AND
        (to_jsonb(OLD) - 'state') = (to_jsonb(NEW) - 'state') THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'invalid arrangement revision transition or mutation';
END;
$$;
CREATE TRIGGER resilience_arrangement_revision_guard
    BEFORE INSERT OR UPDATE OR DELETE ON resilience_arrangement_revisions
    FOR EACH ROW EXECUTE FUNCTION resilience_guard_arrangement_revision();

-- Provider revisions are historical evidence. A correction is a later revision, not an edit.
-- Validity windows for one provider are half-open and must not overlap.
CREATE FUNCTION resilience_guard_provider_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'provider revisions are immutable';
    END IF;
    -- Serialize revision writes for one provider. Updating the provider row also
    -- makes a REPEATABLE READ waiter fail instead of checking a stale snapshot.
    UPDATE resilience_providers
       SET row_version = row_version + 1
     WHERE id = NEW.provider_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'provider revision requires an existing provider';
    END IF;
    IF EXISTS (
        SELECT 1
        FROM resilience_provider_revisions existing
        WHERE existing.provider_id = NEW.provider_id
          AND tstzrange(existing.effective_from, existing.effective_until, '[)')
              && tstzrange(NEW.effective_from, NEW.effective_until, '[)')
    ) THEN
        RAISE EXCEPTION 'provider revision validity overlaps an existing revision';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER resilience_provider_revision_guard
    BEFORE INSERT OR UPDATE OR DELETE ON resilience_provider_revisions
    FOR EACH ROW EXECUTE FUNCTION resilience_guard_provider_revision();

CREATE FUNCTION resilience_guard_provider_revision_child() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'provider revision identifiers and aliases are immutable';
    END IF;
    -- Children belong to the revision snapshot and may be written only with that revision.
    IF NOT EXISTS (
        SELECT 1
        FROM resilience_provider_revisions revision
        WHERE revision.provider_id = NEW.provider_id
          AND revision.revision = NEW.revision
          AND revision.xmin = pg_current_xact_id()::xid
    ) THEN
        RAISE EXCEPTION 'provider revision identifiers and aliases must be written with the revision';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER resilience_provider_identifier_guard
    BEFORE INSERT OR UPDATE OR DELETE ON resilience_provider_identifiers
    FOR EACH ROW EXECUTE FUNCTION resilience_guard_provider_revision_child();
CREATE TRIGGER resilience_provider_alias_guard
    BEFORE INSERT OR UPDATE OR DELETE ON resilience_provider_aliases
    FOR EACH ROW EXECUTE FUNCTION resilience_guard_provider_revision_child();
