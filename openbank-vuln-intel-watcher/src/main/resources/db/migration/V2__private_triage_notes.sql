-- SPDX-License-Identifier: AGPL-3.0-only
-- Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
--
-- ADR-0408 D4: triage notes stay in this database instead of going to the public issue tracker,
-- and each run records how it ended, so a reader can tell "nothing found" from "did not run".
-- vuln_findings.issue_url is no longer written; it is kept for rows of earlier versions.
-- Rollback: ALTER TABLE vuln_findings DROP COLUMN note_summary, DROP COLUMN note_mitigation;
--           ALTER TABLE vuln_runs DROP COLUMN finished_at, DROP COLUMN outcome, DROP COLUMN reason;
-- (the notes themselves are lost; the audit columns and the dedup history stay).
ALTER TABLE vuln_findings
    ADD COLUMN note_summary    TEXT,
    ADD COLUMN note_mitigation TEXT;

ALTER TABLE vuln_runs
    ADD COLUMN finished_at TIMESTAMPTZ,
    ADD COLUMN outcome     VARCHAR(16),
    ADD COLUMN reason      VARCHAR(255);
