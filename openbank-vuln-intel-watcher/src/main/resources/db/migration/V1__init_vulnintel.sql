-- SPDX-License-Identifier: AGPL-3.0-only
-- Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
--
-- ADR-0408 D4: the vuln-intel-watcher's own state.
-- Rollback: DROP TABLE vuln_findings; DROP TABLE vuln_runs;
-- (no dependents; after a rollback the dedup memory is gone, but the GitHub-side hidden marker
-- still prevents a second issue or comment for a CVE already handled — state that in the note.)

-- One row per relevant advisory per run, with the charter's audit.capture fields.
CREATE TABLE vuln_findings (
    id               UUID PRIMARY KEY,
    fingerprint      VARCHAR(64)   NOT NULL,
    vuln_id          VARCHAR(64)   NOT NULL,
    disposition      VARCHAR(40)   NOT NULL,
    issue_url        VARCHAR(512),
    advisory_url     VARCHAR(1024) NOT NULL,
    advisory_sha256  VARCHAR(64),
    matched_on       VARCHAR(255)  NOT NULL,
    affected_images  TEXT          NOT NULL,
    model_id         VARCHAR(128),
    prompt_hash      VARCHAR(64),
    tool_calls       VARCHAR(255)  NOT NULL,
    policy_decision  VARCHAR(255)  NOT NULL,
    recorded_at      TIMESTAMPTZ   NOT NULL
);

CREATE INDEX idx_vuln_findings_fingerprint ON vuln_findings (fingerprint);

-- Run starts, for the charter's runs_per_day limit.
CREATE TABLE vuln_runs (
    id          UUID PRIMARY KEY,
    started_at  TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_vuln_runs_started_at ON vuln_runs (started_at);
