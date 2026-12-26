-- ADR-0407: a document file written without a scan status is stored as PENDING.
--
-- V31 dropped the default. The release before V31 does not write scan_status, so its uploads fail on
-- the NOT NULL column while it still runs next to a newer pod, or after a rollback to it. PENDING is
-- the state without evidence: from V31 on, the service scans such a file before it returns the bytes.
--
-- The default may be dropped again in a later release, once no release from before V31 can run.
--
-- Rollback note: nothing to undo; the default does not affect a release that writes the column. A
-- release from before V31 does not read scan_status and serves files without a scan. Prefer to fix
-- forward, or go back to a release that contains V31.

ALTER TABLE party_document_files ALTER COLUMN scan_status SET DEFAULT 'PENDING';
