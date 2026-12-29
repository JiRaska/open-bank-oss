-- SPDX-License-Identifier: Apache-2.0
-- Opt-in, registered sandbox BANK database only. Never package as a fleet migration.
BEGIN;
SET LOCAL search_path = pg_catalog, public, pg_temp;
CREATE SCHEMA sandbox_close;
REVOKE ALL ON SCHEMA sandbox_close FROM PUBLIC;

-- A shared test cluster needs a separate cluster administrator's registration.
-- Read the actual server identity, never a caller-controlled session parameter.
CREATE FUNCTION sandbox_close.environment() RETURNS text
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
    SELECT CASE
        WHEN EXISTS (SELECT FROM ledger_book_identity) THEN NULL
        WHEN current_database() ~ '_sandbox$' AND NOT EXISTS (SELECT FROM journal_entries WHERE NOT synthetic)
            THEN 'isolated'
        WHEN current_database()='openbank_ledger' THEN (
            SELECT shobj_description(r.oid,'pg_authid') FROM pg_roles r
            WHERE r.rolname='sandbox_close_registration' AND NOT r.rolcanlogin AND NOT r.rolsuper
              AND shobj_description(r.oid,'pg_authid') =
                  format('sandbox-bank:%s:%s:%s',(pg_control_system()).system_identifier,
                         (SELECT oid FROM pg_database WHERE datname=current_database()),current_database())
        )
    END
$$;
DO $$
BEGIN
    IF sandbox_close.environment() IS NULL THEN
        RAISE EXCEPTION 'A registered sandbox bank is required';
    END IF;
END $$;

-- The installer must be a dedicated non-login owner. No untrusted CREATE in public.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_roles WHERE rolname=current_user AND NOT rolcanlogin AND NOT rolsuper
          AND NOT rolcreaterole AND NOT rolcreatedb AND NOT rolreplication AND NOT rolbypassrls
          AND oid=(SELECT relowner FROM pg_class WHERE oid='public.ledger_accounting_day'::regclass)
    ) THEN
        RAISE EXCEPTION 'A dedicated unprivileged NOLOGIN day owner must install the verifier';
    END IF;
    IF EXISTS (
        SELECT FROM pg_roles r
        WHERE r.rolname IN ('sandbox_close_interest','sandbox_close_lending','sandbox_close_billing',
                            'sandbox_close_accounting','sandbox_close_risk','sandbox_close_ledger')
          AND (r.rolcanlogin OR pg_has_role(r.oid,current_user,'MEMBER') OR pg_has_role(current_user,r.oid,'MEMBER'))
    ) THEN
        RAISE EXCEPTION 'Close groups must be NOLOGIN and separate from the verifier owner';
    END IF;
    IF EXISTS (SELECT FROM pg_namespace n, LATERAL aclexplode(n.nspacl) a WHERE n.nspname='public' AND a.grantee=0 AND a.privilege_type='CREATE') THEN
        RAISE EXCEPTION 'public schema must be trusted';
    END IF;
END $$;
ALTER TABLE ledger_accounting_day DROP CONSTRAINT chk_accounting_day_status,
    ADD CONSTRAINT chk_accounting_day_status CHECK (status IN ('OPEN','CUTOFF','TIED_OUT','LOCKED','ADJUSTED'));

-- Every unexplained deposit leg must be paired. Even two unrelated, offsetting legs block close.
CREATE VIEW sandbox_close.unassigned AS
SELECT j.id, j.entry_date, g.code, l.side, l.base_amount, l.base_currency
FROM journal_entries j JOIN journal_lines l ON l.journal_id = j.id
JOIN gl_accounts g ON g.id = l.gl_account_id
WHERE j.status IN ('POSTED','REVERSED') AND g.code IN ('2100','2101','2102','2103')
  AND l.sub_account_id IS NULL;

CREATE VIEW sandbox_close.postings AS
SELECT j.id, j.entry_date, i.idempotency_key, j.transaction_id, count(*) AS legs,
       sum(l.amount) FILTER (WHERE g.code='1200' AND l.side='D' AND l.sub_account_id IS NULL) AS face,
       sum(l.amount) FILTER (WHERE g.code='4003' AND l.side='C' AND l.sub_account_id IS NULL) AS fee,
       sum(l.amount) FILTER (WHERE g.code='2100' AND l.side='C' AND l.sub_account_id IS NOT NULL) AS advance,
       sum(l.amount) FILTER (WHERE g.code='2100' AND l.side='C' AND l.sub_account_id IS NULL) AS reserve,
       sum(l.amount) FILTER (WHERE g.code='2100' AND l.side='D' AND l.sub_account_id IS NULL) AS removed,
       sum(l.amount) FILTER (WHERE g.code='2210' AND l.side='C' AND l.sub_account_id IS NULL
                            AND g.type='LIABILITY' AND g.is_enabled AND g.is_leaf) AS payable
FROM journal_entries j
JOIN ledger_idempotency i ON (i.journal_id,i.journal_entry_date)=(j.id,j.entry_date)
JOIN journal_lines l ON l.journal_id=j.id JOIN gl_accounts g ON g.id=l.gl_account_id
WHERE j.status='POSTED' AND j.synthetic AND j.reversal_of IS NULL AND j.branch_book_id IS NULL
  AND NOT EXISTS (SELECT FROM journal_entries r WHERE r.reversal_of=j.id OR (r.id=j.id AND r.entry_date<>j.entry_date))
  AND (i.idempotency_key LIKE 'factoring:funding:_%' OR i.idempotency_key LIKE 'reserve-adjustment:_%')
GROUP BY j.id,j.entry_date,i.idempotency_key
HAVING bool_and(l.amount=l.base_amount AND l.currency_code='CZK' AND l.base_currency='CZK'
                AND g.currency_code='CZK' AND l.amount>0);

CREATE VIEW sandbox_close.pairs AS
SELECT f.id AS source_id, f.entry_date AS source_date, f.idempotency_key AS funding_key,
       c.id AS correction_id, c.entry_date AS correction_date, f.reserve
FROM sandbox_close.postings f JOIN sandbox_close.postings c
  ON c.idempotency_key='reserve-adjustment:' || f.id::text
WHERE f.idempotency_key LIKE 'factoring:funding:_%' AND f.legs=4 AND f.face=f.advance+f.fee+f.reserve
  AND c.legs=2 AND c.removed=f.reserve AND c.payable=f.reserve AND c.entry_date>f.entry_date
  AND c.transaction_id<>f.transaction_id;

-- Same four signed hash limbs as JournalReadWatermark. Both BREAK and subsequent OK must be fresh.
CREATE FUNCTION sandbox_close.qualified(d date) RETURNS ledger_tieout_runs
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp SET timezone = 'UTC' SET datestyle = 'ISO, YMD' AS $$
    WITH identities AS (
        SELECT encode(public.digest(id::text,'sha256'),'hex') AS h FROM journal_entries WHERE entry_date<=d
    ), population AS (
        SELECT count(*) AS n, encode(public.digest(count(*)::text || ':' ||
            coalesce(sum((('x'||substr(h,1,16))::bit(64)::bigint)::numeric),0)::text || ':' ||
            coalesce(sum((('x'||substr(h,17,16))::bit(64)::bigint)::numeric),0)::text || ':' ||
            coalesce(sum((('x'||substr(h,33,16))::bit(64)::bigint)::numeric),0)::text || ':' ||
            coalesce(sum((('x'||substr(h,49,16))::bit(64)::bigint)::numeric),0)::text,
            'sha256'),'hex') AS fp FROM identities
    ), latest AS (
        SELECT * FROM ledger_tieout_runs WHERE as_of=d AND control_kind='BANK' ORDER BY run_at DESC,id DESC LIMIT 1
    )
    SELECT t.* FROM latest t JOIN ledger_accounting_day a ON a.business_date=d CROSS JOIN population p
    WHERE a.cutoff_at IS NOT NULL AND t.started_at>=a.cutoff_at AND t.run_at BETWEEN t.started_at AND now()
      AND t.accounts_checked=4 AND t.errors=0 AND t.journal_count=p.n AND t.journal_fingerprint=p.fp
      AND NOT EXISTS (SELECT FROM ledger_close_participation WHERE business_date=d AND reported_at>t.started_at)
$$;

-- Only Billing can attest that a specific skipped receipt has no work due. Its
-- dated control export is part of the proof reviewed by Accounting and Risk.
CREATE TABLE sandbox_close.billing_calendar (
    business_date date NOT NULL,
    source_run_id text NOT NULL CHECK (source_run_id ~ '^[0-9a-f]{64}$'),
    export_sha256 text NOT NULL CHECK (export_sha256 ~ '^[0-9a-f]{64}$'),
    attested_by name NOT NULL DEFAULT session_user,
    attested_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (business_date,source_run_id)
);
REVOKE ALL ON sandbox_close.billing_calendar FROM PUBLIC;

-- Preserve the actual failed report. An independently retained source case can
-- establish zero missing work for ADJUSTED only. This never contributes a RAN.
CREATE TABLE sandbox_close.reconciliation (
    report_id uuid PRIMARY KEY REFERENCES ledger_close_participation(id),
    receipt jsonb NOT NULL,
    case_sha256 text NOT NULL UNIQUE CHECK (case_sha256 ~ '^[0-9a-f]{64}$'),
    history_sha256 text NOT NULL CHECK (history_sha256 ~ '^[0-9a-f]{64}$' AND history_sha256<>case_sha256),
    population integer NOT NULL CHECK (population>0),
    exceptions integer NOT NULL CHECK (exceptions>0 AND exceptions<=population),
    verified_total numeric(30,6) NOT NULL CHECK (verified_total>=0 AND verified_total<'Infinity'),
    attested_by name NOT NULL DEFAULT session_user,
    attested_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
REVOKE ALL ON sandbox_close.reconciliation FROM PUBLIC;

-- Each source custodian signs a dated external case and verifies independent
-- historical inputs. Require exact agreement on both the work and its value.
CREATE FUNCTION sandbox_close.reconcile(
    d date, service text, receipt_id uuid, run_hash text, case_hash text, history_hash text,
    expected_count integer, checked_count integer, affected integer,
    expected_czk numeric, checked_czk numeric, pending integer
) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp
SET timezone = 'UTC' SET datestyle = 'ISO, YMD' AS $$
DECLARE
    r ledger_close_participation%ROWTYPE;
BEGIN
    IF service IS NULL OR service NOT IN ('interest','lending') OR sandbox_close.environment() IS NULL
       OR NOT pg_has_role(session_user,'sandbox_close_' || service,'MEMBER')
       OR EXISTS (SELECT FROM unnest(ARRAY['interest','lending','billing','accounting','risk','ledger']) role_name
                  WHERE role_name<>service AND pg_has_role(session_user,'sandbox_close_' || role_name,'MEMBER'))
       OR NOT EXISTS (SELECT FROM ledger_accounting_day WHERE business_date=d AND status='CUTOFF')
    THEN
        RAISE EXCEPTION 'Invalid reconciliation authority or day';
    END IF;
    SELECT * INTO STRICT r FROM ledger_close_participation
    WHERE business_date=d AND participant=service ORDER BY seq DESC LIMIT 1;
    IF (r.id=receipt_id AND r.source_run_id=run_hash AND NOT r.late AND r.outcome='REFUSED'
        AND r.journals_posted=0 AND cardinality(r.exercised_jobs)=0 AND r.reported_at<=clock_timestamp()
        AND r.reported_by<>session_user AND pending=0 AND expected_count=checked_count
        AND expected_czk=checked_czk AND checked_czk=round(checked_czk,6)
        AND CASE service
            WHEN 'interest' THEN r.items_processed+affected=checked_count
                AND r.reason='accrual: '||affected||' posting(s) refused — ACCRUAL_INCOMPLETE: 0 failed, '||
                             affected||' unavailable, 0 product-IR refused, listingFailed=false'
            WHEN 'lending' THEN r.items_processed=0 AND affected=checked_count
                AND r.reason='Lending due job has not completed' AND checked_czk=round(checked_czk,2)
        END) IS NOT TRUE THEN
        RAISE EXCEPTION 'Unresolved or mismatched participant evidence';
    END IF;
    INSERT INTO sandbox_close.reconciliation
        (report_id,receipt,case_sha256,history_sha256,population,exceptions,verified_total)
    VALUES (r.id,to_jsonb(r),case_hash,history_hash,checked_count,affected,checked_czk);
END $$;

CREATE FUNCTION sandbox_close.proof(d date) RETURNS jsonb
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp SET timezone = 'UTC' SET datestyle = 'ISO, YMD' AS $$
    WITH pairs AS MATERIALIZED (
        SELECT * FROM sandbox_close.pairs WHERE source_date<=d AND correction_date>d
    ), reports AS (
        SELECT DISTINCT ON (participant) * FROM ledger_close_participation
        WHERE business_date=d ORDER BY participant,seq DESC
    ), resolved AS (
        SELECT e.* FROM sandbox_close.reconciliation e JOIN reports r ON e.report_id=r.id
        WHERE e.receipt=to_jsonb(r) AND r.outcome='REFUSED'
          AND r.participant IN ('interest','lending')
          AND NOT EXISTS (SELECT FROM unnest(ARRAY['interest','lending','billing','accounting','risk','ledger']) role_name
                          WHERE role_name<>r.participant AND pg_has_role(e.attested_by,'sandbox_close_' || role_name,'MEMBER'))
          AND pg_has_role(e.attested_by,'sandbox_close_' || r.participant,'MEMBER')
    ), coverage AS (
        SELECT sum(reserve) AS total, max(correction_date) AS corrected,
               jsonb_agg(to_jsonb(p) ORDER BY source_id) AS links
        FROM pairs p HAVING count(*)>0 AND count(*)=count(DISTINCT source_id)
          AND count(*)=count(DISTINCT correction_id) AND count(DISTINCT correction_date)=1
    )
    SELECT jsonb_build_object('verdict','RECONCILED_WITH_ADJUSTMENT','day',d,'cutoff',a.cutoff_at,
        'raw',to_jsonb(t),'forward',to_jsonb(ok),'links',c.links,'difference',delta.historical,'residual',delta.historical-c.total,
        'environment',sandbox_close.environment(),
        'billingCalendar',(SELECT to_jsonb(b) FROM sandbox_close.billing_calendar b
            JOIN reports r USING (business_date,source_run_id)
            WHERE r.participant='billing' AND r.outcome='SKIPPED'),
        'reconciliations',coalesce((SELECT jsonb_agg(to_jsonb(e) ORDER BY report_id) FROM resolved e),'[]'::jsonb),
        'reports',(SELECT jsonb_agg(to_jsonb(r) ORDER BY participant) FROM reports r))
    FROM ledger_accounting_day a CROSS JOIN coverage c
    CROSS JOIN LATERAL sandbox_close.qualified(d) t
    CROSS JOIN LATERAL sandbox_close.qualified(c.corrected) ok
    CROSS JOIN LATERAL (
        SELECT sum(CASE side WHEN 'C' THEN base_amount ELSE -base_amount END) AS historical
        FROM sandbox_close.unassigned WHERE entry_date<=d AND code='2100' AND base_currency='CZK'
    ) delta
    WHERE a.business_date=d AND a.status IN ('CUTOFF','ADJUSTED')
      AND t.status='BREAK' AND t.breaks=1 AND ok.status='OK' AND ok.breaks=0
      AND sandbox_close.environment() IS NOT NULL
      AND NOT EXISTS (SELECT FROM journal_entries j JOIN ledger_idempotency i ON j.id=i.journal_id
                      WHERE i.idempotency_key LIKE 'factoring:reserve_release:%')
      AND NOT EXISTS (SELECT FROM journal_entries j JOIN journal_lines l ON j.id=l.journal_id
                      JOIN gl_accounts g ON l.gl_account_id=g.id WHERE g.code='2210' AND l.side='D')
      AND NOT EXISTS (SELECT FROM ledger_accounting_day WHERE business_date<d AND status IN ('OPEN','CUTOFF'))
      AND NOT EXISTS (SELECT FROM ledger_close_evidence WHERE business_date=d)
      AND NOT EXISTS (
          SELECT FROM reports WHERE late OR source_run_id IS NULL OR (
              outcome='RAN' OR EXISTS (SELECT FROM resolved e WHERE e.report_id=reports.id)
              OR (participant='billing' AND outcome='SKIPPED'
                  AND reason IN (
                      'no billing cycle is scheduled on this day; 0 completed fee posting(s) for cycle '||to_char(d,'YYYY-MM'),
                      'billing cycle sweep is switched off; 0 completed fee posting(s) for cycle '||to_char(d,'YYYY-MM')
                  )
                  AND EXISTS (
                      SELECT FROM sandbox_close.billing_calendar b
                      WHERE b.business_date=d AND b.source_run_id=reports.source_run_id
                        AND pg_has_role(b.attested_by,'sandbox_close_billing','MEMBER')
                  )
                  AND journals_posted=0 AND items_processed=0 AND cardinality(exercised_jobs)=0)
          ) IS NOT TRUE
      )
      AND EXISTS (SELECT FROM reports)
      AND (SELECT count(*) FROM sandbox_close.unassigned WHERE entry_date<=d)=jsonb_array_length(c.links)
      AND delta.historical=c.total
      AND NOT EXISTS (
          SELECT FROM sandbox_close.unassigned WHERE entry_date<=c.corrected
          GROUP BY code,base_currency HAVING sum(CASE side WHEN 'C' THEN base_amount ELSE -base_amount END)<>0
      )
$$;

CREATE TABLE sandbox_close.approval (
    business_date date NOT NULL,
    capacity text NOT NULL CHECK (capacity IN ('accounting','risk')),
    reviewer name NOT NULL DEFAULT session_user,
    proof jsonb NOT NULL,
    reviewed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    proof_hash bytea GENERATED ALWAYS AS (public.digest(proof::text,'sha256')) STORED,
    UNIQUE (business_date,capacity,proof_hash),
    UNIQUE (business_date,reviewer,proof_hash)
);
CREATE TABLE sandbox_close.evidence (
    business_date date PRIMARY KEY REFERENCES ledger_accounting_day(business_date),
    proof jsonb NOT NULL,
    approvals jsonb NOT NULL,
    operator_id text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- Billing reviewer verifies the monthly source export and effective schedule under
-- a posting freeze. Registration does not insert or replace a participant receipt.
CREATE FUNCTION sandbox_close.confirm_idle_billing(d date, receipt text, export_hash text) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
BEGIN
    IF sandbox_close.environment() IS NULL OR NOT pg_has_role(session_user,'sandbox_close_billing','MEMBER')
       OR pg_has_role(session_user,'sandbox_close_accounting','MEMBER')
       OR pg_has_role(session_user,'sandbox_close_risk','MEMBER')
       OR pg_has_role(session_user,'sandbox_close_ledger','MEMBER')
       OR NOT EXISTS (SELECT FROM ledger_accounting_day WHERE business_date=d AND status='CUTOFF')
       OR NOT EXISTS (
           SELECT FROM (SELECT * FROM ledger_close_participation WHERE participant='billing' AND business_date=d
                        ORDER BY seq DESC LIMIT 1) r
           WHERE r.source_run_id=receipt AND r.outcome='SKIPPED' AND NOT r.late
             AND r.journals_posted=0 AND r.items_processed=0 AND cardinality(r.exercised_jobs)=0
       ) THEN
        RAISE EXCEPTION 'Missing idle billing receipt or conflicting role';
    END IF;
    INSERT INTO sandbox_close.billing_calendar(business_date,source_run_id,export_sha256)
    VALUES (d,receipt,export_hash);
END $$;

CREATE FUNCTION sandbox_close.review(d date, capacity text, reviewed jsonb) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp SET timezone = 'UTC' SET datestyle = 'ISO, YMD' AS $$
BEGIN
    IF capacity IS NULL OR capacity NOT IN ('accounting','risk') OR
        NOT pg_has_role(session_user, 'sandbox_close_' || capacity, 'MEMBER') OR
        reviewed IS NULL OR reviewed IS DISTINCT FROM sandbox_close.proof(d)
        OR NOT EXISTS (SELECT FROM ledger_accounting_day WHERE business_date=d AND status='CUTOFF') THEN
        RAISE EXCEPTION 'Review denied or stale evidence';
    END IF;
    INSERT INTO sandbox_close.approval(business_date,capacity,proof) VALUES (d,capacity,reviewed);
END $$;

CREATE FUNCTION sandbox_close.accept_day(d date, principals jsonb, jobs jsonb) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp SET timezone = 'UTC' SET datestyle = 'ISO, YMD' AS $$
DECLARE
    snapshot jsonb;
    actor text;
BEGIN
    -- The caller holds the participant and journal fences in the versioned day/outbox transaction.
    IF sandbox_close.environment() IS NULL THEN
        RETURN false;
    END IF;
    SELECT last_transition_by INTO actor FROM ledger_accounting_day WHERE business_date=d AND status='ADJUSTED';
    IF nullif(btrim(actor),'') IS NULL OR EXISTS (SELECT FROM sandbox_close.evidence WHERE business_date=d) THEN
        RETURN false;
    END IF;
    -- Keep the selected verdict current through commit. Contention aborts instead of waiting.
    -- Freeze all inputs to the signed decision until the day and outbox commit.
    LOCK TABLE sandbox_close.approval, sandbox_close.billing_calendar, sandbox_close.reconciliation IN SHARE MODE NOWAIT;
    LOCK TABLE ledger_tieout_runs IN SHARE MODE NOWAIT;
    snapshot := sandbox_close.proof(d);
    IF EXISTS (SELECT FROM jsonb_array_elements(snapshot->'reconciliations') e
               WHERE e->>'attested_by'=actor OR e->>'attested_by'=snapshot->'billingCalendar'->>'attested_by')
       OR snapshot->'billingCalendar'->>'attested_by'=actor THEN
        RETURN false;
    END IF;
    -- Fail closed before expanding any JSON. A quoted JSON object is still a scalar.
    IF snapshot IS NULL OR jsonb_typeof(principals) IS DISTINCT FROM 'object'
       OR jsonb_typeof(jobs) IS DISTINCT FROM 'object' THEN
        RETURN false;
    END IF;
    IF principals='{}' OR jobs='{}' OR NOT principals ?& ARRAY(SELECT jsonb_object_keys(jobs))
       -- A verified refusal accounts for one specific obligation, not every possible schedule.
       OR EXISTS (
           SELECT FROM jsonb_array_elements(snapshot->'reconciliations') e
           WHERE (CASE e->'receipt'->>'participant'
               WHEN 'interest' THEN jobs->'interest' @> '["accrual"]'::jsonb
               WHEN 'lending' THEN jobs->'lending' @> '["accrual","provisioning"]'::jsonb
           END) IS NOT TRUE
       )
       OR (SELECT count(*) FROM jsonb_object_keys(principals)) <> jsonb_array_length(snapshot->'reports')
       OR EXISTS (
           SELECT FROM jsonb_array_elements(snapshot->'reports') r
           WHERE (principals->>(r->>'participant') = r->>'reported_by'
               -- A job is exercised across the month. Daily evidence must be authentic and
               -- may only claim declared jobs. Empty days cannot earn monthly coverage.
               AND coalesce(jobs->(r->>'participant'),'[]'::jsonb) @> (r->'exercised_jobs')) IS NOT TRUE
       ) THEN
        RETURN false;
    END IF;
    INSERT INTO sandbox_close.evidence(business_date,proof,approvals,operator_id)
    SELECT d,snapshot,jsonb_agg(jsonb_build_object('role',capacity,'by',reviewer,'at',reviewed_at)),actor
    FROM sandbox_close.approval WHERE business_date=d AND proof=snapshot
      AND reviewer::text<>actor AND reviewer::text IS DISTINCT FROM snapshot->'billingCalendar'->>'attested_by'
      AND NOT EXISTS (SELECT FROM jsonb_array_elements(snapshot->'reconciliations') e
                      WHERE e->>'attested_by'=reviewer::text)
      AND pg_has_role(reviewer, ('sandbox_close_' || capacity)::name,'MEMBER')
    HAVING count(DISTINCT capacity)=2 AND count(DISTINCT reviewer)=2;
    RETURN FOUND;
END $$;
-- Reject an accidental direct update even when the service is offline.
CREATE FUNCTION sandbox_close.require_evidence() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp SET timezone = 'UTC' SET datestyle = 'ISO, YMD' AS $$
BEGIN
    IF NEW.status='ADJUSTED' AND (TG_OP='INSERT' OR OLD.status<>'CUTOFF'
        OR NOT EXISTS (SELECT FROM sandbox_close.evidence WHERE business_date=NEW.business_date)) THEN
        RAISE EXCEPTION 'Missing adjusted close evidence';
    END IF;
    IF TG_OP='UPDATE' AND OLD.status='ADJUSTED' THEN
        RAISE EXCEPTION 'Adjusted day is terminal';
    END IF;
    RETURN NEW;
END $$;
CREATE CONSTRAINT TRIGGER sandbox_close_guard AFTER INSERT OR UPDATE ON ledger_accounting_day
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION sandbox_close.require_evidence();
CREATE FUNCTION sandbox_close.reject_edit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Adjusted close records are append only';
END $$;
CREATE TRIGGER immutable_reconciliation BEFORE UPDATE OR DELETE OR TRUNCATE ON sandbox_close.reconciliation
    FOR EACH STATEMENT EXECUTE FUNCTION sandbox_close.reject_edit();
CREATE TRIGGER immutable_calendar BEFORE UPDATE OR DELETE OR TRUNCATE ON sandbox_close.billing_calendar
    FOR EACH STATEMENT EXECUTE FUNCTION sandbox_close.reject_edit();
CREATE TRIGGER immutable_approval BEFORE UPDATE OR DELETE OR TRUNCATE ON sandbox_close.approval
    FOR EACH STATEMENT EXECUTE FUNCTION sandbox_close.reject_edit();
CREATE TRIGGER immutable_evidence BEFORE UPDATE OR DELETE OR TRUNCATE ON sandbox_close.evidence
    FOR EACH STATEMENT EXECUTE FUNCTION sandbox_close.reject_edit();
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA sandbox_close FROM PUBLIC;
GRANT USAGE ON SCHEMA sandbox_close TO sandbox_close_interest,sandbox_close_lending;
GRANT EXECUTE ON FUNCTION sandbox_close.reconcile(date,text,uuid,text,text,text,integer,integer,integer,numeric,numeric,integer)
    TO sandbox_close_interest,sandbox_close_lending;
GRANT USAGE ON SCHEMA sandbox_close TO sandbox_close_billing;
GRANT EXECUTE ON FUNCTION sandbox_close.confirm_idle_billing(date,text,text) TO sandbox_close_billing;
GRANT USAGE ON SCHEMA sandbox_close TO sandbox_close_accounting,sandbox_close_risk,sandbox_close_ledger;
GRANT EXECUTE ON FUNCTION sandbox_close.proof(date), sandbox_close.review(date,text,jsonb)
    TO sandbox_close_accounting,sandbox_close_risk;
GRANT EXECUTE ON FUNCTION sandbox_close.accept_day(date,jsonb,jsonb) TO sandbox_close_ledger;
COMMIT;
