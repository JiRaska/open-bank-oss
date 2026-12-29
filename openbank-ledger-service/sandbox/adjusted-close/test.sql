-- SPDX-License-Identifier: Apache-2.0
-- Disposable fixture. No payment, release, customer or outbox writer.
SET timezone='UTC';
CREATE FUNCTION pg_temp.verify(ok boolean, scenario text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF ok IS NOT TRUE THEN RAISE EXCEPTION 'Failed: %',scenario; END IF;
END $$;

-- V44 requires a balanced journal at commit and immutable postings afterwards.
-- Construct each invalid correction at insertion time, then roll back the entire population.
SELECT :'scenario'='normal' AS normal \gset
BEGIN;
INSERT INTO gl_accounts(code,name,type,currency_code)
VALUES ('2210','Retained purchase price','LIABILITY','CZK');
CREATE TEMP TABLE examples AS
SELECT n, :'start_day'::date + CASE WHEN n<=7 THEN 0 ELSE 4 END AS booked,
       CASE WHEN n<=7 THEN :first_amount::numeric/7 ELSE :later_amount::numeric/3 END AS reserve,
       gen_random_uuid() AS src, gen_random_uuid() AS fix
FROM generate_series(1,10) n;
INSERT INTO ledger_accounting_day(id,business_date,status,opened_at,opened_by,cutoff_at)
SELECT gen_random_uuid(),:'start_day'::date+n,'CUTOFF',now()-interval '4 days','fixture',now()-interval '3 days'
FROM generate_series(0,12) n;
INSERT INTO journal_entries(id,transaction_id,entry_date,value_date,status,created_by,synthetic)
SELECT src,gen_random_uuid(),booked,booked,'POSTED',gen_random_uuid(),true FROM examples
UNION ALL SELECT fix,gen_random_uuid(),(:'start_day'::date+12),(:'start_day'::date+12),'POSTED',gen_random_uuid(),NOT (n=1 AND :'scenario'='real_data') FROM examples;
INSERT INTO ledger_idempotency(idempotency_key,journal_id,journal_entry_date)
SELECT 'factoring:funding:'||n,src,booked FROM examples
UNION ALL SELECT 'reserve-adjustment:'||src,fix,(:'start_day'::date+12) FROM examples;

INSERT INTO journal_lines(journal_id,gl_account_id,side,amount,currency_code,base_amount,base_currency,sequence,sub_account_id)
SELECT v.journal,g.id,v.side,v.amount,'CZK',v.amount,'CZK',v.pos,v.customer
FROM examples
CROSS JOIN LATERAL (
    SELECT reserve - CASE WHEN n=1 AND :'scenario'='short_correction' THEN 0.01 ELSE 0 END AS corrected
) amounts
CROSS JOIN LATERAL (VALUES
    (src,'1200','D',reserve+51,1,NULL::uuid),
    (src,'4003','C',1,2,NULL),
    (src,'2100','C',50,3,gen_random_uuid()),
    (src,'2100','C',reserve,4,NULL),
    (fix,'2100','D',corrected,1,CASE WHEN n=1 AND :'scenario' IN ('customer_debit','customer_both') THEN gen_random_uuid() END),
    (fix,'2210','C',corrected,2,CASE WHEN n=1 AND :'scenario' IN ('customer_credit','customer_both') THEN gen_random_uuid() END)
) v(journal,code,side,amount,pos,customer) JOIN gl_accounts g ON g.code=v.code;
INSERT INTO ledger_close_participation(id,business_date,participant,outcome,reported_by,reported_at,exercised_jobs,source_run_id)
SELECT gen_random_uuid(),business_date,'interest','RAN','worker',now()-interval '2 days',
       ARRAY['daily'],encode(digest(business_date::text,'sha256'),'hex') FROM ledger_accounting_day;

-- Move only the independent journal to the correction date for the late residual.
-- Keep it balanced and in the watermark, without changing either cohort or the journal count.
SELECT :'start_day'::date + CASE WHEN :'scenario'='late_unassigned' THEN 12 ELSE 0 END AS background_date \gset
INSERT INTO journal_entries(id,transaction_id,entry_date,value_date,status,created_by,synthetic)
SELECT gen_random_uuid(),gen_random_uuid(),:'background_date'::date,:'background_date'::date,'POSTED',
       gen_random_uuid(),current_database()<>'openbank_ledger' RETURNING id AS background \gset
INSERT INTO journal_lines(journal_id,gl_account_id,side,amount,currency_code,base_amount,base_currency,sequence,sub_account_id)
SELECT :'background'::uuid,g.id,v.side,1,'CZK',1,'CZK',v.pos,
       CASE WHEN :'scenario'='late_unassigned' THEN NULL ELSE v.customer END
FROM (VALUES ('1200','D',1,NULL::uuid),('2100','C',2,gen_random_uuid())) v(code,side,pos,customer)
JOIN gl_accounts g ON g.code=v.code;

-- Generate the population watermark independently, in limb order.
INSERT INTO ledger_tieout_runs(id,as_of,run_at,status,accounts_checked,breaks,errors,started_at,journal_count,journal_fingerprint)
SELECT gen_random_uuid(),business_date,now()-interval '1 hour',
       CASE WHEN n=21 THEN 'OK' ELSE 'BREAK' END,4,CASE WHEN n=21 THEN 0 ELSE 1 END,0,
       now()-interval '2 hours',n,encode(digest(n::text||':'||limbs,'sha256'),'hex')
FROM ledger_accounting_day
CROSS JOIN LATERAL (
    SELECT max(pop) AS n,string_agg(total::text,':' ORDER BY limb) AS limbs FROM (
        SELECT limb,count(*) AS pop,sum((('x'||substr(encode(digest(j.id::text,'sha256'),'hex'),
            1+16*limb,16))::bit(64)::bigint)::numeric) AS total
        FROM journal_entries j CROSS JOIN generate_series(0,3) limb
        WHERE j.entry_date<=business_date GROUP BY limb
    ) hashes
) watermark;

SET CONSTRAINTS ALL IMMEDIATE;
\if :normal
COMMIT;
CREATE FUNCTION pg_temp.try_close(
    d date, declared_jobs jsonb DEFAULT '{"interest":["daily","monthly"]}'
) RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    UPDATE ledger_accounting_day SET status='ADJUSTED',last_transition_by='operator',version=version+1
    WHERE business_date=d AND status='CUTOFF';
    IF NOT FOUND OR NOT sandbox_close.accept_day(d,
            CASE WHEN declared_jobs ? 'lending' THEN '{"interest":"worker","lending":"loans-svc"}'
                 WHEN declared_jobs ? 'billing' THEN '{"interest":"worker","billing":"billing-svc"}' ELSE '{"interest":"worker"}' END::jsonb,
            declared_jobs) THEN
        RAISE EXCEPTION 'blocked' USING ERRCODE='P0002';
    END IF;
    RETURN true;
EXCEPTION WHEN no_data_found THEN RETURN false;
END $$;
SELECT pg_temp.verify(NOT pg_temp.try_close(:'start_day'::date),'no review');
SELECT pg_temp.verify(sandbox_close.proof((:'start_day'::date+1)) IS NULL,'oldest first');
\if :shared
BEGIN;
COMMENT ON ROLE sandbox_close_registration IS NULL;
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL,'registration revoked');
ROLLBACK;
\endif
BEGIN;
UPDATE ledger_close_participation SET outcome='REFUSED',reason='missing due run';
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL,'refused participant');
ROLLBACK;
BEGIN;
UPDATE ledger_close_participation SET participant='billing',outcome='SKIPPED',
    exercised_jobs='{}',reason='billing cycle sweep is switched off';
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL,'disabled worker');
UPDATE ledger_close_participation SET reason='billing cycle sweep is switched off; 0 completed fee posting(s) for cycle '||to_char(business_date,'YYYY-MM');
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL,'unconfirmed disabled cycle');
SELECT source_run_id AS receipt FROM ledger_close_participation WHERE business_date=:'start_day'::date \gset
SET SESSION AUTHORIZATION billing_owner;
SELECT sandbox_close.confirm_idle_billing(:'start_day'::date,:'receipt',repeat('a',64));
RESET SESSION AUTHORIZATION;
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date)->'billingCalendar'->>'attested_by'='billing_owner','source confirmation');
UPDATE ledger_close_participation SET reason='no billing cycle is scheduled on this day; 0 completed fee posting(s) for cycle '||to_char(business_date,'YYYY-MM');
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NOT NULL,'calendar receipt');
UPDATE ledger_close_participation SET reason='billing cycle sweep is switched off; 0 completed fee posting(s) for cycle 1999-01';
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL,'wrong cycle');
UPDATE ledger_close_participation SET reason='billing cycle sweep is switched off; 0 completed fee posting(s) for cycle '||to_char(business_date,'YYYY-MM'),
    source_run_id=repeat('b',64);
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL,'substituted receipt');
ROLLBACK;
BEGIN;
UPDATE ledger_tieout_runs SET journal_fingerprint=repeat('0',64) WHERE as_of=:'start_day'::date;
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL,'stale fingerprint');
ROLLBACK;
BEGIN;
UPDATE ledger_tieout_runs SET errors=1 WHERE as_of=(:'start_day'::date+12);
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL,'forward error');
ROLLBACK;
BEGIN;
UPDATE ledger_idempotency SET idempotency_key='unrelated' WHERE journal_id=(SELECT fix FROM examples WHERE n=1);
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL,'missing link');
ROLLBACK;

-- Historical refusal is preserved, including the missing source job.
BEGIN;
UPDATE ledger_close_participation SET outcome='REFUSED',items_processed=4,exercised_jobs='{}',
    reason='accrual: 2 posting(s) refused — ACCRUAL_INCOMPLETE: 0 failed, 2 unavailable, 0 product-IR refused, listingFailed=false'
WHERE business_date=:'start_day'::date;
INSERT INTO ledger_close_participation(id,business_date,participant,outcome,reported_by,reported_at,reason,source_run_id)
VALUES (gen_random_uuid(),:'start_day','lending','REFUSED','loans-svc',now()-interval '2 days',
        'Lending due job has not completed',repeat('f',64));
SELECT pg_temp.verify(sandbox_close.proof(:'start_day') IS NULL,'unresolved refusals');
SELECT id AS ir,source_run_id AS ih FROM ledger_close_participation
WHERE business_date=:'start_day' AND participant='interest' \gset
SELECT id AS lr FROM ledger_close_participation WHERE participant='lending' \gset

CREATE FUNCTION pg_temp.attempt(d date, service text, report uuid, receipt text, expected integer DEFAULT 6,
                                amount numeric DEFAULT 1.25, pending integer DEFAULT 0,
                                affected integer DEFAULT 2) RETURNS boolean
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM sandbox_close.reconcile(d,service,report,receipt,repeat('a',64),repeat('b',64),expected,6,affected,1.25,amount,pending);
    RETURN true;
EXCEPTION WHEN raise_exception OR no_data_found OR unique_violation OR insufficient_privilege THEN RETURN false;
END $$;
SET SESSION AUTHORIZATION reviewer_a;
SELECT pg_temp.verify(NOT pg_temp.attempt(:'start_day','interest',:'ir',:'ih'),'reviewer cannot attest');
RESET SESSION AUTHORIZATION;
SET SESSION AUTHORIZATION interest_owner;
SELECT pg_temp.verify(NOT pg_temp.attempt(:'start_day','lending',:'lr',repeat('f',64),affected => 6),'source isolation');
SELECT pg_temp.verify(NOT pg_temp.attempt(:'start_day','interest',:'ir',repeat('0',64)),'wrong source');
SELECT pg_temp.verify(NOT pg_temp.attempt(:'start_day','interest',:'ir',:'ih',5),'partial population');
SELECT pg_temp.verify(NOT pg_temp.attempt(:'start_day','interest',:'ir',:'ih',6,1.250001),'interest difference');
SELECT pg_temp.verify(NOT pg_temp.attempt(:'start_day','interest',:'ir',:'ih',6,1.25,1),'pending work');
SELECT pg_temp.verify(pg_temp.attempt(:'start_day','interest',:'ir',:'ih'),'interest check');
SELECT pg_temp.verify(NOT pg_temp.attempt(:'start_day','interest',:'ir',:'ih'),'duplicate check');
RESET SESSION AUTHORIZATION;
SELECT pg_temp.verify(sandbox_close.proof(:'start_day') IS NULL,'lending unresolved');
SET SESSION AUTHORIZATION lending_owner;
SELECT sandbox_close.reconcile(:'start_day','lending',:'lr',repeat('f',64),repeat('c',64),repeat('d',64),5,5,5,90,90,0);
RESET SESSION AUTHORIZATION;
SELECT pg_temp.verify(jsonb_array_length(sandbox_close.proof(:'start_day')->'reconciliations')=2,'two independent cases');
SELECT pg_temp.verify(NOT pg_temp.try_close(:'start_day','{"interest":["accrual"],"lending":["provisioning"]}'),'missing reviews');
SET SESSION AUTHORIZATION reviewer_a;
SELECT sandbox_close.review(:'start_day','accounting',sandbox_close.proof(:'start_day'));
RESET SESSION AUTHORIZATION;
SET SESSION AUTHORIZATION reviewer_b;
SELECT sandbox_close.review(:'start_day','risk',sandbox_close.proof(:'start_day'));
RESET SESSION AUTHORIZATION;
SAVEPOINT original;
INSERT INTO ledger_close_participation(id,business_date,participant,outcome,reason,reported_by,reported_at,source_run_id)
VALUES (gen_random_uuid(),:'start_day','interest','REFUSED','different failure','worker',now(),repeat('9',64));
SELECT pg_temp.verify(sandbox_close.proof(:'start_day') IS NULL,'superseded failure');
ROLLBACK TO original;
REVOKE sandbox_close_interest FROM interest_owner;
SELECT pg_temp.verify(sandbox_close.proof(:'start_day') IS NULL,'revoked source authority');
ROLLBACK TO original;
SELECT pg_temp.verify(pg_temp.try_close(:'start_day','{"interest":["accrual"],"lending":["accrual","provisioning"]}'),'reconciled day');
SELECT pg_temp.verify(jsonb_array_length(proof->'reconciliations')=2
    AND proof->'reports'->0->>'outcome'='REFUSED' AND proof->'reports'->1->>'outcome'='REFUSED',
    'original reports retained') FROM sandbox_close.evidence WHERE business_date=:'start_day';
SELECT pg_temp.verify(count(*)=2,'no new reports') FROM ledger_close_participation WHERE business_date=:'start_day';
ROLLBACK;

-- Rehearse twelve independent decisions in order, two with a missed lending cycle.
BEGIN;
UPDATE ledger_close_participation SET outcome='REFUSED',items_processed=4,exercised_jobs='{}',
    reason='accrual: 2 posting(s) refused — ACCRUAL_INCOMPLETE: 0 failed, 2 unavailable, 0 product-IR refused, listingFailed=false'
WHERE business_date<:'start_day'::date+12;
INSERT INTO ledger_close_participation(id,business_date,participant,outcome,reported_by,reported_at,reason,source_run_id)
SELECT gen_random_uuid(),business_date,'lending','REFUSED','loans-svc',now()-interval '2 days',
       'Lending due job has not completed',encode(digest('loan:'||business_date,'sha256'),'hex')
FROM ledger_accounting_day WHERE business_date BETWEEN :'start_day'::date+10 AND :'start_day'::date+11;
SELECT format($cmd$
    SET SESSION AUTHORIZATION %1$I;
    SELECT sandbox_close.reconcile(%2$L,%3$L,%4$L,%5$L,%6$L,%7$L,6,6,%8$s,1.25,1.25,0);
    RESET SESSION AUTHORIZATION;
$cmd$,participant||'_owner',business_date,participant,id,source_run_id,
    encode(digest('case:'||id,'sha256'),'hex'),encode(digest('history:'||id,'sha256'),'hex'),
    CASE WHEN participant='interest' THEN 2 ELSE 6 END)
FROM ledger_close_participation WHERE outcome='REFUSED' ORDER BY business_date,participant
\gexec
SELECT format($cmd$
    SET SESSION AUTHORIZATION reviewer_a;
    SELECT sandbox_close.review(%1$L,'accounting',sandbox_close.proof(%1$L));
    RESET SESSION AUTHORIZATION;
    SET SESSION AUTHORIZATION reviewer_b;
    SELECT sandbox_close.review(%1$L,'risk',sandbox_close.proof(%1$L));
    RESET SESSION AUTHORIZATION;
    SELECT pg_temp.verify(pg_temp.try_close(%1$L,%2$L),'historical reconciliation sequence');
$cmd$,business_date,CASE WHEN business_date>=:'start_day'::date+10
    THEN '{"interest":["accrual"],"lending":["accrual","provisioning"]}' ELSE '{"interest":["accrual"]}' END)
FROM ledger_accounting_day WHERE business_date<:'start_day'::date+12 ORDER BY business_date
\gexec
SELECT pg_temp.verify(count(*)=12 AND sum(jsonb_array_length(proof->'reconciliations'))=14
                      AND bool_and(jsonb_array_length(approvals)=2),'twelve reconciled snapshots')
FROM sandbox_close.evidence;
SELECT pg_temp.verify(count(*)=14,'refusals preserved') FROM ledger_close_participation WHERE outcome='REFUSED';
SELECT pg_temp.verify(count(*)=21,'population unchanged') FROM journal_entries;
ROLLBACK;

-- A single login with both entitlements cannot supply two decisions.
BEGIN;
GRANT sandbox_close_risk TO reviewer_a;
SELECT set_config('fixture.start_day',:'start_day',true);
SET SESSION AUTHORIZATION reviewer_a;
SELECT sandbox_close.review(:'start_day'::date,'accounting',sandbox_close.proof(:'start_day'::date));
DO $$
DECLARE
    d date := current_setting('fixture.start_day')::date;
BEGIN
    PERFORM sandbox_close.review(d,'risk',sandbox_close.proof(d));
    RAISE EXCEPTION 'Duplicate reviewer accepted';
EXCEPTION WHEN unique_violation THEN NULL;
END $$;
RESET SESSION AUTHORIZATION;
ROLLBACK;

-- Billing confirmation is additional to both reviews. With a matching
-- participant receipt, retain the original skip and calendar in the decision.
BEGIN;
INSERT INTO ledger_close_participation(id,business_date,participant,outcome,reason,reported_by,reported_at,source_run_id)
SELECT gen_random_uuid(),business_date,'billing','SKIPPED',
    'billing cycle sweep is switched off; 0 completed fee posting(s) for cycle '||to_char(business_date,'YYYY-MM'),
    'billing-svc',now()-interval '2 days',repeat('c',64)
FROM ledger_accounting_day WHERE business_date=:'start_day'::date;
SET SESSION AUTHORIZATION billing_owner;
SELECT sandbox_close.confirm_idle_billing(:'start_day'::date,repeat('c',64),repeat('d',64));
RESET SESSION AUTHORIZATION;
SELECT pg_temp.verify(NOT pg_temp.try_close(:'start_day'::date,'{"interest":["daily","monthly"],"billing":["fee"]}'),'billing confirmation alone');
SET SESSION AUTHORIZATION reviewer_a;
SELECT sandbox_close.review(:'start_day'::date,'accounting',sandbox_close.proof(:'start_day'::date));
RESET SESSION AUTHORIZATION;
SET SESSION AUTHORIZATION reviewer_b;
SELECT sandbox_close.review(:'start_day'::date,'risk',sandbox_close.proof(:'start_day'::date));
RESET SESSION AUTHORIZATION;
SELECT pg_temp.verify(pg_temp.try_close(:'start_day'::date,'{"interest":["daily","monthly"],"billing":["fee"]}'),'verified empty billing cycle');
SELECT pg_temp.verify(proof->'billingCalendar'->>'export_sha256'=repeat('d',64)
    AND proof->'reports'->0->>'outcome'='SKIPPED','no fabricated completion')
    FROM sandbox_close.evidence WHERE business_date=:'start_day'::date;
ROLLBACK;

SELECT format($cmd$
    BEGIN;
    SET SESSION AUTHORIZATION reviewer_a;
    SELECT sandbox_close.review(%1$L,'accounting',sandbox_close.proof(%1$L));
    RESET SESSION AUTHORIZATION;
    SELECT pg_temp.verify(NOT pg_temp.try_close(%1$L),'one reviewer');
    SET SESSION AUTHORIZATION reviewer_b;
    SELECT sandbox_close.review(%1$L,'risk',sandbox_close.proof(%1$L));
    RESET SESSION AUTHORIZATION;
    COMMIT;
    -- Both reviewers approved the daily receipt. Only the declared job set changes.
    SELECT pg_temp.verify(NOT pg_temp.try_close(%1$L,'{"interest":["monthly"]}'),'undeclared daily job');
    BEGIN;
    UPDATE ledger_close_participation SET late=true WHERE business_date=%1$L;
    SELECT pg_temp.verify(NOT pg_temp.try_close(%1$L),'changed report');
    ROLLBACK;
    SELECT pg_temp.verify(pg_temp.try_close(%1$L),'day close');
    SELECT pg_temp.verify(NOT pg_temp.try_close(%1$L),'replay');
$cmd$,business_date) FROM ledger_accounting_day WHERE business_date<(:'start_day'::date+12) ORDER BY business_date
\gexec
SELECT pg_temp.verify(count(*)=12 AND bool_and(
    jsonb_array_length(proof->'links')=CASE WHEN business_date<(:'start_day'::date+4) THEN 7 ELSE 10 END
    AND (proof->>'difference')::numeric=:first_amount + CASE WHEN business_date<(:'start_day'::date+4) THEN 0 ELSE :later_amount END
    AND proof->'raw'->>'status'='BREAK' AND (proof->>'residual')::numeric=0
    AND jsonb_array_length(approvals)=2
),'twelve daily snapshots') FROM sandbox_close.evidence;
SELECT pg_temp.verify(count(*)=12,'historical breaks preserved') FROM ledger_tieout_runs WHERE status='BREAK';
SELECT pg_temp.verify(count(*)=21,'no generated journal') FROM journal_entries;
SELECT pg_temp.verify(count(*)=12,'terminal state') FROM ledger_accounting_day WHERE status='ADJUSTED' AND tied_out_at IS NULL;
SELECT business_date,proof->>'difference' AS historical,proof->>'residual' AS residual FROM sandbox_close.evidence ORDER BY 1;

DO $$
BEGIN
    BEGIN
        UPDATE sandbox_close.evidence SET proof='{}';
        RAISE EXCEPTION 'Mutable evidence' USING ERRCODE='23514';
    EXCEPTION WHEN raise_exception THEN NULL;
    END;
    BEGIN
        DELETE FROM sandbox_close.approval;
        RAISE EXCEPTION 'Removable approval' USING ERRCODE='23514';
    EXCEPTION WHEN raise_exception THEN NULL;
    END;
END $$;
\else
-- Distinguish the two residuals from a stale or incomplete tie-out run.
SELECT :'scenario' IN ('short_correction','late_unassigned') AS check_residual \gset
\if :check_residual
SELECT pg_temp.verify((sandbox_close.qualified(:'start_day'::date)).status='BREAK'
    AND (sandbox_close.qualified(:'start_day'::date+12)).status='OK'
    AND (sandbox_close.qualified(:'start_day'::date+12)).journal_count=21,'fresh reports');
SELECT pg_temp.verify(count(*)=7 AND sum(CASE side WHEN 'C' THEN base_amount ELSE -base_amount END)=:first_amount,
    'unchanged historical difference')
FROM sandbox_close.unassigned WHERE entry_date<=:'start_day'::date AND code='2100' AND base_currency='CZK';
SELECT pg_temp.verify(sum(CASE side WHEN 'C' THEN base_amount ELSE -base_amount END)
    = CASE WHEN :'scenario'='short_correction' THEN 0.01 ELSE 1 END,'nonzero forward residual')
FROM sandbox_close.unassigned WHERE entry_date<=(:'start_day'::date+12) AND code='2100' AND base_currency='CZK';
SELECT pg_temp.verify(count(*)=CASE WHEN :'scenario'='short_correction' THEN 6 ELSE 7 END,'eligible links')
FROM sandbox_close.pairs WHERE source_date<=:'start_day'::date AND correction_date>:'start_day'::date;
\endif
SELECT pg_temp.verify(sandbox_close.proof(:'start_day'::date) IS NULL, :'scenario');
ROLLBACK;
\endif
