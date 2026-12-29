-- SPDX-License-Identifier: Apache-2.0
-- Isolated test identities, for disposable containers only.
CREATE ROLE sandbox_close_accounting;
CREATE ROLE sandbox_close_risk;
CREATE ROLE sandbox_close_ledger;
CREATE ROLE sandbox_close_billing;
CREATE ROLE sandbox_close_interest;
CREATE ROLE sandbox_close_lending;
CREATE ROLE interest_owner LOGIN IN ROLE sandbox_close_interest;
CREATE ROLE lending_owner LOGIN IN ROLE sandbox_close_lending;
CREATE ROLE billing_owner LOGIN IN ROLE sandbox_close_billing;
CREATE ROLE reviewer_a LOGIN IN ROLE sandbox_close_accounting;
CREATE ROLE reviewer_b LOGIN IN ROLE sandbox_close_risk;

-- Exercise the real installer privileges without using an application or superuser owner.
CREATE ROLE fixture_close_owner NOLOGIN;
DO $$
BEGIN
    EXECUTE format('GRANT CREATE ON DATABASE %I TO fixture_close_owner', current_database());
END $$;
GRANT USAGE,CREATE ON SCHEMA public TO fixture_close_owner;
ALTER TABLE ledger_accounting_day OWNER TO fixture_close_owner;
GRANT SELECT ON ledger_book_identity, ledger_close_participation, ledger_close_evidence,
    journal_entries, journal_lines, gl_accounts, ledger_idempotency, ledger_tieout_runs TO fixture_close_owner;
GRANT REFERENCES (id) ON ledger_close_participation TO fixture_close_owner;
GRANT UPDATE ON ledger_tieout_runs TO fixture_close_owner;
GRANT EXECUTE ON FUNCTION pg_control_system() TO fixture_close_owner;
