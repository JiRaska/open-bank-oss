-- Persist the two verified people separately from staff account names. Do not infer the
-- person of a historical proposal from today's account owner. Keep old evidence read-only.
-- Rollback: disable lifecycle mutations before reverting binaries. Retain the nullable
-- columns for audit and only retire them in a forward migration after evidence retention.
ALTER TABLE delegation_lifecycle_approvals
    ADD COLUMN maker_person TEXT,
    ADD COLUMN checker_person TEXT,
    ADD CONSTRAINT chk_lifecycle_person_binding CHECK (
        (maker_person IS NULL AND checker_person IS NULL)
        OR (maker_person IS NOT NULL AND length(trim(maker_person)) > 0 AND (
            (state = 'PROPOSED' AND checker_person IS NULL)
            OR (state IN ('REJECTED', 'EXECUTED') AND checker_person IS NOT NULL
                AND length(trim(checker_person)) > 0
                AND lower(trim(checker_person)) <> lower(trim(maker_person)))
        ))
    );
