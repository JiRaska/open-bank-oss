-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
--
-- ADR-0352 §11.4 / phase 5 simulation gate: the evidence publish-ir records for every IR
-- publication, in the publishing transaction. One row per published revision: the server-side
-- synthetic portfolio it was simulated over (seed, size, range), the exact candidate and baseline
-- hashes it binds to, the verdict, and the checker's acknowledgement when the gate required one.
--
-- Rollback: append-only and read by nothing but the evidence endpoint and the gate itself. To roll
-- back, deploy the previous image first (it never reads the table), then DROP TABLE
-- catalog_publish_simulation_evidence. Dropping it destroys the publication evidence, so archive
-- the rows before dropping in any environment that holds real publications. The table is
-- append-only in the database itself: a trigger refuses UPDATE and DELETE, so drop the trigger and
-- its function before the table (DROP TRIGGER ... ; DROP FUNCTION
-- forbid_publish_simulation_evidence_mutation(); DROP TABLE ...).

CREATE TABLE catalog_publish_simulation_evidence (
    id                       UUID PRIMARY KEY,
    revision_id              UUID         NOT NULL UNIQUE REFERENCES catalog_revisions (id),
    offering_id              UUID         NOT NULL,
    kind                     VARCHAR(16)  NOT NULL CHECK (kind IN ('FIRST_PUBLISH', 'NEW_CONTRACTS', 'REPRICE')),
    candidate_hash           CHAR(64)     NOT NULL,
    baseline_revision_id     UUID,
    baseline_hash            CHAR(64),
    valid                    BOOLEAN      NOT NULL,
    identical                BOOLEAN      NOT NULL,
    changed_accounts         INTEGER      NOT NULL CHECK (changed_accounts >= 0),
    threshold_crossed        INTEGER      NOT NULL CHECK (threshold_crossed >= 0),
    materiality_threshold    NUMERIC(19, 4) NOT NULL,
    portfolio_seed           BIGINT       NOT NULL,
    portfolio_size           INTEGER      NOT NULL CHECK (portfolio_size > 0),
    range_from               DATE         NOT NULL,
    range_to                 DATE         NOT NULL,
    diff_sha256              CHAR(64)     NOT NULL,
    acknowledgement_required BOOLEAN      NOT NULL,
    acknowledged_by          VARCHAR(256),
    acknowledgement_reason   VARCHAR(2000),
    recorded_at              TIMESTAMPTZ  NOT NULL,
    CHECK (valid),
    CHECK (NOT acknowledgement_required OR (acknowledged_by IS NOT NULL AND acknowledgement_reason IS NOT NULL))
);

CREATE INDEX catalog_publish_simulation_evidence_offering ON catalog_publish_simulation_evidence (offering_id);

-- Evidence is written once, in the publishing transaction, and never changed: refuse every row
-- UPDATE and DELETE at the database, whatever the client (same idiom as V12's approvals). TRUNCATE
-- is deliberately not trapped: test fixtures reset the catalog with TRUNCATE ... CASCADE, and a
-- statement trigger would fire on the empty table too.
CREATE FUNCTION forbid_publish_simulation_evidence_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'publish simulation evidence is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER publish_simulation_evidence_append_only
    BEFORE UPDATE OR DELETE ON catalog_publish_simulation_evidence
    FOR EACH ROW EXECUTE FUNCTION forbid_publish_simulation_evidence_mutation();
