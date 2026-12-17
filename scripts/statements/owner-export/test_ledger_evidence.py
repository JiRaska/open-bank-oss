"""Opt-in contract test using the real Ledger schema in owned disposable PostgreSQL."""

import json
import time
import uuid
from decimal import Decimal

from test_fixture import HERE, IMAGE, REPO, docker

MIGRATIONS = (
    "V1__init_ledger.sql",
    "V3__ledger_governance.sql",
    "V7__add_sub_account_id_to_journal_lines.sql",
    "V12__unique_reversal_of.sql",
    "V27__synthetic_journal_dimension.sql",
    "V36__raw_journal_history_snapshots.sql",
    "V51__branch_disbursement_books.sql",
)
ACCOUNT = "00000000-0000-4000-8000-000000000001"
JOURNAL = "00000000-0000-4000-8000-000000000002"
TRANSACTION = "00000000-0000-4000-8000-000000000003"
ENTRY = "2026-08-31"


def main():
    name = "historical-ledger-evidence-" + uuid.uuid4().hex[:12]
    container = docker(
        "run",
        "-d",
        "--rm",
        "--name",
        name,
        "--pull=never",
        "--network=none",
        "--memory=256m",
        "--cpus=0.5",
        "-e",
        "POSTGRES_HOST_AUTH_METHOD=trust",
        IMAGE,
    ).stdout.strip()
    try:
        until = time.monotonic() + 45
        while docker(
            "exec", container, "pg_isready", "-h", "127.0.0.1", check=False
        ).returncode:
            if time.monotonic() > until:
                raise TimeoutError("Disposable fixture failed to initialize")
            time.sleep(0.5)

        def psql(sql, *, check=True):
            return docker(
                "exec", "-i", container, "psql", "-XqAt", "-U", "postgres",
                "--set=ON_ERROR_STOP=1", "--set=VERBOSITY=verbose",
                data=sql, check=check,
            )

        migrations = REPO / "openbank-ledger-service/src/main/resources/db/migration"
        for filename in MIGRATIONS:
            psql("BEGIN;\n" + (migrations / filename).read_text() + "\nCOMMIT;")

        psql(f"""
            CREATE ROLE fixture_owner_reader;
            CREATE ROLE fixture_projection;
            GRANT SELECT (id, transaction_id, entry_date, value_date, status, synthetic,
                          branch_book_id, reversal_of, origin_kind, origin_record_id,
                          origin_submitter, origin_reversal_of_transaction_id)
                ON journal_entries TO fixture_owner_reader;
            GRANT SELECT (id, journal_id, sequence, gl_account_id, sub_account_id, side,
                          currency_code, amount, base_currency, base_amount, fx_rate)
                ON journal_lines TO fixture_owner_reader;
            GRANT SELECT (id, code, type, currency_code) ON gl_accounts TO fixture_owner_reader;
            GRANT SELECT (id, transaction_id, entry_date) ON journal_entries TO fixture_projection;
            INSERT INTO journal_entries (
                id, transaction_id, entry_date, value_date, status, created_by,
                origin_kind, origin_record_id, origin_submitter
            ) VALUES ('{JOURNAL}', '{TRANSACTION}', '{ENTRY}', '{ENTRY}', 'POSTED', '{ACCOUNT}',
                      'INTEREST_CAPITALIZATION', '{TRANSACTION}', 'service-account-openbank-interest');
            INSERT INTO journal_lines (
                journal_id, gl_account_id, side, amount, currency_code,
                base_amount, base_currency, sequence, sub_account_id
            ) SELECT '{JOURNAL}', g.id, v.side, v.amount, 'CZK', v.amount, 'CZK', v.sequence, v.pocket::uuid
              FROM (VALUES ('4000', 'D', 14.000000, 1, NULL),
                           ('2002', 'C', 12.000000, 2, '{ACCOUNT}'),
                           ('2000', 'C', 2.000000, 3, NULL)) v(code, side, amount, sequence, pocket)
              JOIN gl_accounts g ON g.code = v.code;
        """)

        query = (HERE / "ledger-journal-evidence.sql").read_text()

        def run(*, role="fixture_owner_reader", check=True, **overrides):
            params = {"journal_id": JOURNAL, "ledger_entry_date": ENTRY, "account_id": ACCOUNT, "currency": "CZK"}
            setup = "".join(f"\\set {key} '{value}'\n" for key, value in (params | overrides).items())
            return psql(f"SET ROLE {role};\n" + setup + query, check=check)

        def capture(**kwargs):
            return json.loads(run(**kwargs).stdout, parse_float=Decimal)

        limited = run(role="fixture_projection", check=False)
        assert limited.returncode and not limited.stdout and "42501" in limited.stderr
        assert psql(
            "SELECT has_table_privilege('fixture_owner_reader','journal_entries','INSERT');"
        ).stdout.strip() == "f"

        result = capture()
        assert result["status"] == "LEDGER_EVIDENCE_CAPTURED"
        assert result["coverage"] == "ATTACHED_LEDGER_VIEW_ONLY"
        assert result["assessment"] == "OWNER_REVIEW_REQUIRED"
        assert result["databaseView"] and result["observedAt"]
        assert result["journal"]["origin"]["sourceRecordId"] == TRANSACTION
        assert result["journal"]["reversalOfJournalId"] is None
        assert [leg["amount"] for leg in result["journal"]["lines"]] == [Decimal(14), Decimal(12), Decimal(2)]
        assert all(leg["fxRate"] is None for leg in result["journal"]["lines"])
        assert result["incomingReversals"] == {
            "observedCountLowerBound": 0, "journalLinkCountLowerBound": 0,
            "transactionLinkCountLowerBound": 0, "mayHaveMore": False,
        }
        for params, status in (
            ({"journal_id": ACCOUNT}, "INCOMPLETE_MISSING_JOURNAL"),
            ({"account_id": TRANSACTION}, "INCOMPLETE_POCKET_SCOPE"),
            ({"ledger_entry_date": "2026-09-01"}, "INCOMPLETE_ENTRY_DATE_MISMATCH"),
        ):
            assert capture(**params) == {"status": status}

        def excluded(change, verdict, reset):
            psql(change)
            assert capture()["assessment"] == verdict
            psql(reset)

        excluded(
            f"UPDATE journal_lines SET currency_code='EUR', fx_rate=1 WHERE journal_id='{JOURNAL}' AND sequence=1;",
            "EXCLUDED_FX",
            f"UPDATE journal_lines SET currency_code='CZK', fx_rate=NULL WHERE journal_id='{JOURNAL}' AND sequence=1;",
        )
        excluded(
            f"UPDATE journal_entries SET origin_reversal_of_transaction_id='{ACCOUNT}' WHERE id='{JOURNAL}';",
            "EXCLUDED_REVERSAL",
            f"UPDATE journal_entries SET origin_reversal_of_transaction_id=NULL WHERE id='{JOURNAL}';",
        )
        psql(f"UPDATE journal_lines SET sub_account_id='{ACCOUNT}' WHERE journal_id='{JOURNAL}' AND sequence=3;")
        assert capture() == {"status": "INCOMPLETE_POCKET_SCOPE"}
        psql(f"UPDATE journal_lines SET sub_account_id=NULL WHERE journal_id='{JOURNAL}' AND sequence=3;")

        psql(f"""
            INSERT INTO journal_entries (
                transaction_id, entry_date, value_date, status, created_by, reversal_of,
                origin_kind, origin_record_id, origin_submitter, origin_reversal_of_transaction_id
            ) VALUES (gen_random_uuid(),'2026-09-01','2026-09-01','POSTED','{ACCOUNT}','{JOURNAL}',
                      'INTEREST_CAPITALIZATION','{ACCOUNT}','service-account-openbank-interest','{TRANSACTION}');
        """)
        reversed_journal = capture()
        assert reversed_journal["assessment"] == "EXCLUDED_REVERSAL"
        assert reversed_journal["incomingReversals"] == {
            "observedCountLowerBound": 1, "journalLinkCountLowerBound": 1,
            "transactionLinkCountLowerBound": 1, "mayHaveMore": False,
        }
        psql(f"""
            INSERT INTO journal_entries (
                transaction_id, entry_date, value_date, status, created_by,
                origin_kind, origin_record_id, origin_submitter, origin_reversal_of_transaction_id
            ) VALUES (gen_random_uuid(),'2026-09-02','2026-09-02','POSTED','{ACCOUNT}',
                      'INTEREST_CAPITALIZATION','{ACCOUNT}','service-account-openbank-interest','{TRANSACTION}');
        """)
        incoming = capture()["incomingReversals"]
        assert incoming == {
            "observedCountLowerBound": 2, "journalLinkCountLowerBound": 1,
            "transactionLinkCountLowerBound": 2, "mayHaveMore": True,
        }
        psql(f"""
            INSERT INTO journal_entries (id, transaction_id, entry_date, value_date, status, created_by)
            VALUES ('{JOURNAL}',gen_random_uuid(),'2026-09-01','2026-09-01','POSTED','{ACCOUNT}');
        """)
        assert capture() == {"status": "INCOMPLETE_AMBIGUOUS_JOURNAL"}
        print("Ledger evidence fixture: bounded full legs, scoped access, FX, reversals and ambiguity passed")
    finally:
        docker("rm", "-f", "-v", container)


if __name__ == "__main__":
    main()
