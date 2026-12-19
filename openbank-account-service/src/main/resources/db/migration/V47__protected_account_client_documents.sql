-- Client-supplied documents handed to front-line staff for a protected-account request (o.s.ř.
-- §304c). Always UNVERIFIED: a copy a client brings to a branch is evidence of a hand-over, never
-- the court's §304d(3) notice. Legal still records and verifies the real notice on the request.
-- Nothing here references the request's status, deadlines or court_notice_source_message_id.
--
-- Append-only: a trigger refuses UPDATE and DELETE, so the hand-over record cannot be rewritten.
-- V48 replaces the trigger to admit exactly one UPDATE, lawful erasure.
-- V45 records the filer of the protected-account request.
--
-- Rollback: additive table. Stop the writer (ProtectedAccountClientDocumentResource) and keep the
-- table — it is evidence once any production row exists. Only on an environment with no rows:
-- DROP TABLE protected_account_client_documents; DROP FUNCTION protected_account_client_documents_append_only();
CREATE TABLE protected_account_client_documents (
    id             UUID PRIMARY KEY,
    request_id     UUID         NOT NULL REFERENCES protected_account_requests (id),
    document_kind  VARCHAR(32)  NOT NULL,
    reference      VARCHAR(128) NOT NULL,
    file_name      VARCHAR(255),
    content_type   VARCHAR(64),
    size_bytes     INTEGER,
    content        BYTEA,
    -- Computed by the database so the integrity hash cannot disagree with the stored bytes.
    content_sha256 CHAR(64) GENERATED ALWAYS AS (encode(sha256(content), 'hex')) STORED,
    verification   VARCHAR(16)  NOT NULL DEFAULT 'UNVERIFIED',
    supplied_by    VARCHAR(255) NOT NULL,
    supplied_at    TIMESTAMPTZ  NOT NULL,
    CONSTRAINT chk_pa_client_doc_kind CHECK (document_kind IN (
        'COURT_LETTER_COPY', 'DEBTOR_REQUEST_COPY', 'IDENTITY_DOCUMENT', 'OTHER')),
    CONSTRAINT chk_pa_client_doc_unverified CHECK (verification = 'UNVERIFIED'),
    CONSTRAINT chk_pa_client_doc_content_whole CHECK (
        num_nonnulls(content, content_type, size_bytes) IN (0, 3)),
    CONSTRAINT chk_pa_client_doc_type CHECK (
        content_type IS NULL OR content_type IN ('application/pdf', 'image/png', 'image/jpeg')),
    CONSTRAINT chk_pa_client_doc_size CHECK (
        size_bytes IS NULL OR (size_bytes > 0 AND size_bytes <= 5242880 AND size_bytes = octet_length(content)))
);

CREATE INDEX idx_pa_client_documents_request ON protected_account_client_documents (request_id, supplied_at);

CREATE FUNCTION protected_account_client_documents_append_only() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'protected_account_client_documents is append-only';
END;
$$;

CREATE TRIGGER trg_pa_client_documents_append_only
    BEFORE UPDATE OR DELETE ON protected_account_client_documents
    FOR EACH ROW EXECUTE FUNCTION protected_account_client_documents_append_only();
