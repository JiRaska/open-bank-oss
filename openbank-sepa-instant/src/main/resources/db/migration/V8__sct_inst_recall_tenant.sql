-- #20857: an SCT Inst recall needs the submitting staff tenant, not the current caller's tenant.
-- No default and no backfill: a previous payment carries no proof of its tenant.
-- ROLLBACK: pause recalls and roll back all nodes. Prefer retaining attribution. To discard it permanently:
-- DROP TRIGGER trg_sct_inst_original_tenant ON sct_inst_payments;
-- DROP FUNCTION guard_sct_inst_original_tenant();
-- ALTER TABLE sct_inst_payments DROP COLUMN originating_tenant;
SET LOCAL lock_timeout = '5s';

ALTER TABLE sct_inst_payments
    ADD COLUMN originating_tenant VARCHAR(128),
    ADD CONSTRAINT chk_sct_inst_original_tenant CHECK (
        originating_tenant IS NULL OR originating_tenant ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$'
    );

CREATE FUNCTION guard_sct_inst_original_tenant() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.originating_tenant IS DISTINCT FROM OLD.originating_tenant THEN
        RAISE EXCEPTION 'SCT Inst tenant is fixed at creation' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_sct_inst_original_tenant
    BEFORE UPDATE ON sct_inst_payments
    FOR EACH ROW EXECUTE FUNCTION guard_sct_inst_original_tenant();
