-- SPDX-License-Identifier: Apache-2.0
-- Disposable databases only. Used by the SQL regression and the HTTP integration test.
INSERT INTO gl_accounts(code,name,type,currency_code)
VALUES ('2210','Retained purchase price','LIABILITY','CZK');
CREATE TEMP TABLE examples AS
SELECT n, current_setting('fixture.start_day')::date + CASE WHEN n<=7 THEN 0 ELSE 4 END AS booked,
       CASE WHEN n<=7 THEN current_setting('fixture.first_amount')::numeric/7 ELSE current_setting('fixture.later_amount')::numeric/3 END AS reserve,
       gen_random_uuid() AS src, gen_random_uuid() AS fix
FROM generate_series(1,10) n;
INSERT INTO ledger_accounting_day(id,business_date,status,opened_at,opened_by,cutoff_at)
SELECT gen_random_uuid(),current_setting('fixture.start_day')::date+n,'CUTOFF',now()-interval '4 days','fixture',now()-interval '3 days'
FROM generate_series(0,12) n;
INSERT INTO journal_entries(id,transaction_id,entry_date,value_date,status,created_by,synthetic)
SELECT src,gen_random_uuid(),booked,booked,'POSTED',gen_random_uuid(),true FROM examples
UNION ALL SELECT fix,gen_random_uuid(),(current_setting('fixture.start_day')::date+12),(current_setting('fixture.start_day')::date+12),'POSTED',gen_random_uuid(),NOT (n=1 AND current_setting('fixture.scenario')='real_data') FROM examples;
INSERT INTO ledger_idempotency(idempotency_key,journal_id,journal_entry_date)
SELECT 'factoring:funding:'||n,src,booked FROM examples
UNION ALL SELECT 'reserve-adjustment:'||src,fix,(current_setting('fixture.start_day')::date+12) FROM examples;

INSERT INTO journal_lines(journal_id,gl_account_id,side,amount,currency_code,base_amount,base_currency,sequence,sub_account_id)
SELECT v.journal,g.id,v.side,v.amount,'CZK',v.amount,'CZK',v.pos,v.customer
FROM examples
CROSS JOIN LATERAL (
    SELECT reserve - CASE WHEN n=1 AND current_setting('fixture.scenario')='short_correction' THEN 0.01 ELSE 0 END AS corrected
) amounts
CROSS JOIN LATERAL (VALUES
    (src,'1200','D',reserve+51,1,NULL::uuid),
    (src,'4003','C',1,2,NULL),
    (src,'2100','C',50,3,gen_random_uuid()),
    (src,'2100','C',reserve,4,NULL),
    (fix,'2100','D',corrected,1,CASE WHEN n=1 AND current_setting('fixture.scenario') IN ('customer_debit','customer_both') THEN gen_random_uuid() END),
    (fix,'2210','C',corrected,2,CASE WHEN n=1 AND current_setting('fixture.scenario') IN ('customer_credit','customer_both') THEN gen_random_uuid() END)
) v(journal,code,side,amount,pos,customer) JOIN gl_accounts g ON g.code=v.code;
INSERT INTO ledger_close_participation(id,business_date,participant,outcome,reported_by,reported_at,exercised_jobs,source_run_id)
SELECT gen_random_uuid(),business_date,'interest','RAN','worker',now()-interval '2 days',
       ARRAY['daily'],encode(digest(business_date::text,'sha256'),'hex') FROM ledger_accounting_day WHERE opened_by='fixture';

-- Move only the independent journal to the correction date for the late residual.
-- Keep it balanced and in the watermark, without changing either cohort or the journal count.
WITH background AS (
INSERT INTO journal_entries(id,transaction_id,entry_date,value_date,status,created_by,synthetic)
SELECT gen_random_uuid(),gen_random_uuid(),stamp,stamp,'POSTED',
       gen_random_uuid(),current_database()<>'openbank_ledger'
FROM (SELECT current_setting('fixture.start_day')::date +
    CASE WHEN current_setting('fixture.scenario')='late_unassigned' THEN 12 ELSE 0 END AS stamp) b RETURNING id
)
INSERT INTO journal_lines(journal_id,gl_account_id,side,amount,currency_code,base_amount,base_currency,sequence,sub_account_id)
SELECT background.id,g.id,v.side,1,'CZK',1,'CZK',v.pos,
       CASE WHEN current_setting('fixture.scenario')='late_unassigned' THEN NULL ELSE v.customer END
FROM background CROSS JOIN (VALUES
    (CASE WHEN current_setting('fixture.scenario')='unkeyed_debit' THEN '2210' ELSE '1200' END,'D',1,NULL::uuid),
    ('2100','C',2,gen_random_uuid())
) v(code,side,pos,customer)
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
) watermark WHERE opened_by='fixture';
