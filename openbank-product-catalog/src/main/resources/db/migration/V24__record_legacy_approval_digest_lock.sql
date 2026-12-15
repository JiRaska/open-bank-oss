-- #18049: the role-approval digest used to bind the draft's optimistic-lock version (`revision`) instead
-- of its business revision number. The application now binds the number, and keeps every approval given
-- under the earlier form verifiable (ADR-0394 D7: wrap, never rehash). An earlier-form digest can only be
-- recomputed if the lock version it was computed at is known, and that value is not derivable from the
-- approval row once the draft has been written again. This records it while it still is.
--
-- catalog_revision_role_approvals is immutable evidence (trigger from V14), so the lock version is kept
-- in an append-only side table instead of a new column that would need an UPDATE.
--
-- Rollout condition: drain every pre-#18049 pod before this migration applies (deploy this release with strategy
-- Recreate or maxSurge 0), or allow no draft writes while old and new pods overlap. An old pod's draft write moves
-- the lock without recording the approvals it binds, which orphans them exactly as before #18049; an old pod's
-- approval is recorded by the next new-pod draft write, and one that splits a draft's approvals across digests is
-- refused for approval and publication until the content is changed and the draft re-approved.
-- Rollback note: DROP TABLE catalog_revision_role_approval_legacy_locks and its trigger function. No other row
-- is touched, so the previous application version runs unchanged against the schema either way. After the drop,
-- legacy approvals on drafts stop verifying at the next draft write (the pre-#18049 behaviour); published
-- revisions are unaffected, they verify against the digest frozen at publication.
CREATE TABLE catalog_revision_role_approval_legacy_locks (
    approval_id   UUID PRIMARY KEY REFERENCES catalog_revision_role_approvals (id),
    lock_revision BIGINT NOT NULL
);

CREATE FUNCTION forbid_legacy_approval_lock_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'legacy approval lock records are immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER catalog_revision_role_approval_legacy_locks_immutable
    BEFORE UPDATE OR DELETE ON catalog_revision_role_approval_legacy_locks
    FOR EACH ROW EXECUTE FUNCTION forbid_legacy_approval_lock_mutation();

-- Each approval on a draft is recorded at that draft's CURRENT lock version. For an approval given since the
-- draft's last write that is the version it was computed at (approving never writes the revision row), so it keeps
-- verifying. An approval given BEFORE the last write was already orphaned by that write under the pre-#18049 code:
-- it is recorded at a version it was never computed at, its digest therefore never matches, and it stays exactly
-- as invalid as it already was. Recording it is harmless and keeps this backfill a single statement.
-- Published revisions need nothing: they verify against their frozen approval_digest.
INSERT INTO catalog_revision_role_approval_legacy_locks (approval_id, lock_revision)
SELECT a.id, r.lock_version
FROM catalog_revision_role_approvals a
JOIN catalog_revisions r ON r.id = a.revision_id
WHERE r.state = 'DRAFT';
