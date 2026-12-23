-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
--
-- ADR-0220 D3.5 / issue #19255. `party_adverse_state` is keyed by (party, state), so one
-- `loan.stage_changed` with daysPastDue = 0 cleared ARREARS for the whole party even when
-- another loan was still overdue. This table keeps the latest observation per loan. The party
-- exclusion is derived from it: ARREARS stays while any loan of that party is overdue.
--
-- `observed_at` is the event's `occurredAt`, falling back to `asOf`. A later or repeated event
-- whose timestamp is not strictly newer than the stored row is ignored, so a late delivery
-- cannot reopen or clear a loan the newer event already decided.
--
-- No data backfill. The stage-changed messages already consumed carried no in-body eventType
-- and were acked without writing ARREARS. They are not replayed, and a migration must not embed
-- live loan or party ids. Seeding from lending's current provisioning snapshot is an operator
-- action after this deploys, not part of the application migration.
--
-- Rollback: DROP TABLE loan_arrears_observation;

CREATE TABLE loan_arrears_observation (
    loan_id     UUID         NOT NULL PRIMARY KEY,
    party_id    UUID         NOT NULL,
    overdue     BOOLEAN      NOT NULL,
    observed_at TIMESTAMPTZ  NOT NULL
);

CREATE INDEX ix_loan_arrears_observation_party_overdue
    ON loan_arrears_observation (party_id, overdue);
