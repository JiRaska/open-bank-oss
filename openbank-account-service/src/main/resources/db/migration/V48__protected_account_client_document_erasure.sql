-- GDPR retention and erasure for client-supplied protected-account documents (V47).
--
-- V47 made the table append-only by refusing every UPDATE and DELETE, which left no way to honour
-- a retention period or a lawful erasure. This keeps DELETE refused (the hand-over record stays as
-- a tombstone) and admits exactly ONE kind of UPDATE: erasure, which nulls the content and the file
-- name, replaces the free-text reference with the fixed value 'ERASED' (either may name a person)
-- and records when, by whom and why. Every other column must stay identical, and an erased row can never change
-- again. The generated content_sha256 becomes NULL with the content; size and type stay as evidence
-- of what was handed over.
--
-- retain_until: supplied_at + 7 years, aligned with governance.yaml retentionPolicy (the service
-- sets it on insert from openbank.protected-account.client-document-retention-days). Past it, the
-- retention sweep erases.
--
-- Rollback: restore V47's trigger function body (refuse all UPDATE/DELETE), drop the erasure
-- constraints and columns. Erased content, file names and references cannot be restored by a rollback.
ALTER TABLE protected_account_client_documents
    ADD COLUMN retain_until   TIMESTAMPTZ,
    ADD COLUMN erased_at      TIMESTAMPTZ,
    ADD COLUMN erased_by      VARCHAR(255),
    ADD COLUMN erasure_reason VARCHAR(32);

-- The V47 trigger still points to the refuse-every-UPDATE function. Flyway runs this migration in
-- one transaction, so dropping and recreating the trigger here exposes no unguarded window.
DROP TRIGGER trg_pa_client_documents_append_only ON protected_account_client_documents;

UPDATE protected_account_client_documents SET retain_until = supplied_at + INTERVAL '7 years';

ALTER TABLE protected_account_client_documents
    ALTER COLUMN retain_until SET NOT NULL,
    DROP CONSTRAINT chk_pa_client_doc_content_whole,
    ADD CONSTRAINT chk_pa_client_doc_content_whole CHECK (
        num_nonnulls(content, content_type, size_bytes) IN (0, 3)
        OR (erased_at IS NOT NULL AND content IS NULL)),
    ADD CONSTRAINT chk_pa_client_doc_erasure_whole CHECK (
        num_nonnulls(erased_at, erased_by, erasure_reason) IN (0, 3)),
    ADD CONSTRAINT chk_pa_client_doc_erasure_reason CHECK (
        erasure_reason IS NULL OR erasure_reason IN ('RETENTION_EXPIRED', 'DATA_SUBJECT_REQUEST', 'LEGAL_ORDER')),
    ADD CONSTRAINT chk_pa_client_doc_erased_empty CHECK (
        erased_at IS NULL OR (content IS NULL AND file_name IS NULL AND reference = 'ERASED'));

CREATE INDEX idx_pa_client_documents_retention ON protected_account_client_documents (retain_until)
    WHERE erased_at IS NULL;

CREATE OR REPLACE FUNCTION protected_account_client_documents_append_only() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'UPDATE'
        AND NEW.erasure_reason = 'RETENTION_EXPIRED'
        AND NEW.erased_at <= OLD.retain_until THEN
        RAISE EXCEPTION 'retention has not expired for protected_account_client_documents';
    END IF;
    IF TG_OP = 'UPDATE'
        AND OLD.erased_at IS NULL
        AND NEW.erased_at IS NOT NULL
        AND NEW.content IS NULL
        AND NEW.id = OLD.id
        AND NEW.request_id = OLD.request_id
        AND NEW.document_kind = OLD.document_kind
        AND NEW.reference = 'ERASED'
        AND NEW.file_name IS NULL
        AND NEW.content_type IS NOT DISTINCT FROM OLD.content_type
        AND NEW.size_bytes IS NOT DISTINCT FROM OLD.size_bytes
        AND NEW.verification = OLD.verification
        AND NEW.supplied_by = OLD.supplied_by
        AND NEW.supplied_at = OLD.supplied_at
        AND NEW.retain_until = OLD.retain_until
        AND (NEW.erasure_reason <> 'RETENTION_EXPIRED' OR NEW.erased_at > OLD.retain_until) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'protected_account_client_documents is append-only (erasure is the only permitted update)';
END;
$$;

CREATE TRIGGER trg_pa_client_documents_append_only
    BEFORE UPDATE OR DELETE ON protected_account_client_documents
    FOR EACH ROW EXECUTE FUNCTION protected_account_client_documents_append_only();
