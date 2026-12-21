-- Rollback: disable all entity-scoped access and preserve grant and approval evidence before
-- dropping the table. Dropping the table revokes all access but removes local audit evidence.
CREATE TABLE resilience_entity_access_grants (
    grant_id UUID PRIMARY KEY,
    person_id VARCHAR(256) NOT NULL CHECK (length(btrim(person_id)) > 0),
    entity_id VARCHAR(256) NOT NULL CHECK (length(btrim(entity_id)) > 0),
    approved_by VARCHAR(256) NOT NULL CHECK (length(btrim(approved_by)) > 0),
    requested_by VARCHAR(256) NOT NULL CHECK (length(btrim(requested_by)) > 0),
    approved_at TIMESTAMPTZ NOT NULL,
    valid_from TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    revoked_by VARCHAR(256),
    approval_ref VARCHAR(256) NOT NULL CHECK (length(btrim(approval_ref)) > 0),
    CHECK (requested_by <> approved_by),
    CHECK (person_id <> approved_by),
    CHECK (expires_at > valid_from),
    CHECK ((revoked_at IS NULL) = (revoked_by IS NULL)),
    CHECK (revoked_by IS NULL OR length(btrim(revoked_by)) > 0)
);
CREATE INDEX resilience_entity_access_lookup
    ON resilience_entity_access_grants (person_id, entity_id, valid_from, expires_at)
    WHERE revoked_at IS NULL;

-- Preserve the approved scope and evidence. Revocation is the only permitted update.
CREATE FUNCTION resilience_entity_grant_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'entity access grants cannot be deleted';
    END IF;
    IF OLD.revoked_at IS NOT NULL OR NEW.revoked_at IS NULL OR NEW.revoked_by IS NULL
       OR (NEW.grant_id, NEW.person_id, NEW.entity_id, NEW.requested_by, NEW.approved_by,
           NEW.approved_at, NEW.valid_from, NEW.expires_at, NEW.approval_ref)
          IS DISTINCT FROM
          (OLD.grant_id, OLD.person_id, OLD.entity_id, OLD.requested_by, OLD.approved_by,
           OLD.approved_at, OLD.valid_from, OLD.expires_at, OLD.approval_ref) THEN
        RAISE EXCEPTION 'entity access grant is immutable except for revocation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER resilience_entity_grant_no_rewrite
    BEFORE UPDATE OR DELETE ON resilience_entity_access_grants
    FOR EACH ROW EXECUTE FUNCTION resilience_entity_grant_immutable();
