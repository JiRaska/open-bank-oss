-- SPDX-License-Identifier: Apache-2.0
-- Read only on Billing with psql -v cycle=YYYY-MM. Under a posting freeze,
-- independently verify calendar scope and replay coverage before signing.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL search_path = pg_catalog, public, pg_temp;
SET LOCAL timezone = 'UTC';
WITH bounds AS (
    SELECT (:'cycle'||'-01')::date AS first_day
), cycle AS (
    SELECT first_day, (first_day + interval '1 month')::date AS after_cycle
    FROM bounds WHERE to_char(first_day,'YYYY-MM')=:'cycle'
), counts AS (
    SELECT first_day, after_cycle,
        (SELECT count(*) FROM billing_close_required_job
         WHERE business_date>=first_day AND business_date<after_cycle) AS obligations,
        (SELECT count(*) FROM billing_close_job_run
         WHERE business_date>=first_day AND business_date<after_cycle) AS runs,
        (SELECT count(*) FROM billing_cycle_assessment WHERE cycle_id=:'cycle') AS assessments,
        (SELECT count(*) FROM assessed_fee WHERE cycle_id=:'cycle') AS fees
    FROM cycle
)
SELECT current_database() AS source_database, transaction_timestamp() AS captured_at,
       pg_current_snapshot() AS snapshot, counts.*,
       (obligations=0 AND runs=0 AND assessments=0 AND fees=0) AS empty_cycle
FROM counts;
ROLLBACK;
