-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Four-eyes approval and frozen content for FINREP/COREP supervisory submissions.
--
-- Until now package_hash covered only the manifest (template, period, revision, framework and
-- taxonomy versions), never the figures: approving it attested nothing about the numbers, and the
-- figures a transport would send were re-rendered live. PACKAGED now freezes the rendered figures
-- in package_content and hashes them with the manifest; APPROVED is a second person attesting
-- that hash, and only an APPROVED revision can be claimed for transmission.
--
-- Existing PACKAGED rows keep package_content NULL. They cannot be approved as they stand (there
-- is nothing to attest) and are re-packaged on the next package call.
--
-- Rollback: only while no row is APPROVED —
--   ALTER TABLE finrep_submission DROP CONSTRAINT ck_finrep_submission_four_eyes;
--   ALTER TABLE finrep_submission DROP CONSTRAINT finrep_submission_state_check;
--   ALTER TABLE finrep_submission ADD CONSTRAINT finrep_submission_state_check CHECK (state IN
--     ('DRAFT','PACKAGED','SUBMITTING','OUTCOME_UNKNOWN','SUBMITTED','ACKNOWLEDGED','REJECTED'));
--   ALTER TABLE finrep_submission DROP COLUMN package_content, DROP COLUMN approved_by, DROP COLUMN approved_at;
ALTER TABLE finrep_submission DROP CONSTRAINT finrep_submission_state_check;
ALTER TABLE finrep_submission ADD CONSTRAINT finrep_submission_state_check CHECK (state IN
    ('DRAFT', 'PACKAGED', 'APPROVED', 'SUBMITTING', 'OUTCOME_UNKNOWN', 'SUBMITTED', 'ACKNOWLEDGED', 'REJECTED'));

ALTER TABLE finrep_submission
    ADD COLUMN package_content TEXT,
    ADD COLUMN approved_by     VARCHAR(255),
    ADD COLUMN approved_at     TIMESTAMPTZ;

ALTER TABLE finrep_submission ADD CONSTRAINT ck_finrep_submission_four_eyes
    CHECK (approved_by IS NULL OR approved_by <> packaged_by);

-- The reporting officer's register reads newest-created first by keyset (created_at, id).
CREATE INDEX ix_finrep_submission_created ON finrep_submission (created_at DESC, id DESC);
