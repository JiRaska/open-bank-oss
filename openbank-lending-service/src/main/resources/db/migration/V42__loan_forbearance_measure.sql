-- SPDX-License-Identifier: Apache-2.0
-- One row per forbearance measure GRANTED to a loan (#9888). Until now a reschedule left only an
-- outbox event behind, so "which exposures carry a forbearance measure on this date" had no answer
-- in the domain. An assessment (loan status FORBEARANCE_ASSESSED) is not a granted measure and is
-- deliberately not recorded here.
--
-- was_non_performing is the recorded IFRS 9 assessment that stood when the measure was granted
-- (stage 3 = credit-impaired); NULL means the loan had no assessment then, i.e. unknown, not "no".
--
-- V39-V41 are claimed by open branches; the deployed service runs Flyway out-of-order.
--
-- Rollback: export the table first (granted measures made after this migration exist only here and
-- in the loan.rescheduled events), then DROP TABLE loan_forbearance_measure
-- and the indexes idx_loan_provisioning_as_of and idx_lending_outbox_rescheduled.

CREATE TABLE loan_forbearance_measure (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    loan_id             UUID NOT NULL REFERENCES loan(id),
    loan_version        BIGINT,
    granted_on          DATE NOT NULL,
    was_non_performing  BOOLEAN,
    granted_by          VARCHAR(128) NOT NULL,
    recorded_at         TIMESTAMPTZ NOT NULL,
    UNIQUE (loan_id, loan_version)
);

CREATE INDEX idx_loan_forbearance_measure_granted ON loan_forbearance_measure (loan_id, granted_on);

-- The report reads one day of a table that grows by one row per loan per day.
CREATE INDEX idx_loan_provisioning_as_of ON loan_provisioning (as_of);
CREATE INDEX idx_lending_outbox_rescheduled ON lending_outbox (aggregate_id) WHERE event_type = 'loan.rescheduled';

-- Measures granted before this table existed, from the events the service itself emitted. Outbox
-- retention is off by default for this service, so the rows are still there; where an operator has
-- purged them the measure cannot be recovered here. The event's own occurredAt is the grant time; events
-- older than that field fall back to created_at, which V16 replaced for rows it found implausible.
-- A reschedule served by an older instance while this rolls out is counted by the report instead.
INSERT INTO loan_forbearance_measure (loan_id, loan_version, granted_on, was_non_performing, granted_by, recorded_at)
SELECT o.aggregate_id,
       NULL,
       (e.granted_at AT TIME ZONE 'Europe/Prague')::date,
       (SELECT p.stage::text = 'STAGE_3'
        FROM loan_provisioning p
        WHERE p.loan_id = o.aggregate_id AND p.created_at < e.granted_at
        ORDER BY p.created_at DESC, p.id DESC
        LIMIT 1),
       'migration:v42-backfill',
       e.granted_at
FROM lending_outbox o
JOIN loan l ON l.id = o.aggregate_id
CROSS JOIN LATERAL (
    SELECT coalesce((o.payload::jsonb ->> 'occurredAt')::timestamptz, o.created_at) AS granted_at
) e
WHERE o.event_type = 'loan.rescheduled';
