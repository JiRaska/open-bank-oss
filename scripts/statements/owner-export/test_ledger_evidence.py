"""Opt-in contract test over a subset of the Ledger migrations in owned disposable PostgreSQL.

The subset is the tables and columns the owner-export queries read. It deliberately omits V44
(ADR-0372), whose append-only and balance-at-commit triggers refuse in-place UPDATEs of posted
journals. The mutation cases below therefore model rows the query must classify, such as rows
written before V44 or by a defect, not states a current production write path can create.
"""

import json
import sys
import time
import uuid
from decimal import Decimal
from pathlib import Path

# The gate runs every fixture with `python3 -I`, which leaves this directory off sys.path.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_fixture import HERE, IMAGE, REPO, docker

MIGRATIONS = (
    "V1__init_ledger.sql",
    "V3__ledger_governance.sql",
    "V7__add_sub_account_id_to_journal_lines.sql",
    "V8__journal_partition_lifecycle.sql",
    "V12__unique_reversal_of.sql",
    "V27__synthetic_journal_dimension.sql",
    "V36__raw_journal_history_snapshots.sql",
    "V51__branch_disbursement_books.sql",
)
ACCOUNT = "00000000-0000-4000-8000-000000000001"
JOURNAL = "00000000-0000-4000-8000-000000000002"
TRANSACTION = "00000000-0000-4000-8000-000000000003"
ENTRY = "2026-08-31"


def check_partition_observation(psql):
    psql(f"""
        CREATE ROLE fixture_partition_reader;
        GRANT SELECT (id,parent_table,partition_name,action,dry_run,executed_at)
            ON partition_lifecycle_audit TO fixture_partition_reader;
        INSERT INTO journal_entries(transaction_id,entry_date,value_date,created_by,status)
        VALUES (gen_random_uuid(),'2028-08-31','2028-08-31','{ACCOUNT}','POSTED'),
               (gen_random_uuid(),'2029-01-03','2029-01-03','{ACCOUNT}','POSTED');
    """)
    assert psql("""SELECT has_table_privilege('fixture_partition_reader','journal_entries','SELECT'),
                         has_table_privilege('fixture_partition_reader','partition_lifecycle_audit','INSERT');
                """).stdout.strip() == "f|f"
    params = (
        "SET ROLE fixture_partition_reader;\n"
        "\\set ledger_schema 'public'\n"
        "\\set entry_date '2028-08-31'\n"
        "\\set reversal_through '2029-01-03'\n"
    )
    query = (HERE / "ledger-partition-observation.sql").read_text()
    year_bound = "FOR VALUES FROM ('2028-01-01') TO ('2029-01-01')"

    def snapshot():
        return json.loads(psql(params + query).stdout)

    before = snapshot()
    assert before["databaseView"] and not before["childrenMayBeTruncated"]
    assert before["candidateTables"] == [
        {"year": 2028, "tablePresent": True}, {"year": 2029, "tablePresent": False},
    ]
    assert {year_bound, "DEFAULT"} <= {row["bound"] for row in before["children"]}
    assert psql("SELECT tableoid::regclass FROM journal_entries WHERE entry_date='2029-01-03';").stdout.strip() == (
        "journal_entries_default"
    )
    # The standalone DDL and optional audit insert commit in different transactions.
    psql("ALTER TABLE journal_entries DETACH PARTITION journal_entries_2028;")
    detached = snapshot()
    assert year_bound not in {row["bound"] for row in detached["children"]}
    assert detached["candidateTables"][0] == {"year": 2028, "tablePresent": True}
    assert detached["retentionAudit"] == []
    assert psql("SELECT count(*) FROM journal_entries WHERE entry_date='2028-08-31';").stdout.strip() == "0"
    assert psql("SELECT count(*) FROM journal_entries_2028;").stdout.strip() == "1"
    psql("""
        INSERT INTO partition_lifecycle_audit(parent_table,partition_name,action,reason,dry_run)
        VALUES ('journal_entries','journal_entries_2028','DETACH','synthetic later audit',false);
    """)
    (audit,) = snapshot()["retentionAudit"]
    assert audit["action"] == "DETACH" and not audit["dryRun"] and audit["year"] == 2028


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
            params = {"ledger_schema": "public", "journal_id": JOURNAL, "ledger_entry_date": ENTRY, "account_id": ACCOUNT, "currency": "CZK"}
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
            ({"currency": "czk"}, "INCOMPLETE_POCKET_SCOPE"),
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
        excluded(
            f"UPDATE journal_lines SET amount=3, base_amount=3 WHERE journal_id='{JOURNAL}' AND sequence=3;",
            "EXCLUDED_UNBALANCED",
            f"UPDATE journal_lines SET amount=2, base_amount=2 WHERE journal_id='{JOURNAL}' AND sequence=3;",
        )
        excluded(
            f"UPDATE journal_entries SET synthetic=true WHERE id='{JOURNAL}';",
            "EXCLUDED_JOURNAL_STATE",
            f"UPDATE journal_entries SET synthetic=false WHERE id='{JOURNAL}';",
        )
        excluded(
            f"UPDATE journal_entries SET status='PENDING' WHERE id='{JOURNAL}';",
            "EXCLUDED_JOURNAL_STATE",
            f"UPDATE journal_entries SET status='POSTED' WHERE id='{JOURNAL}';",
        )
        excluded(
            f"""UPDATE journal_entries SET origin_kind=NULL, origin_record_id=NULL, origin_submitter=NULL
                WHERE id='{JOURNAL}';""",
            "ORIGIN_REVIEW",
            f"""UPDATE journal_entries SET origin_kind='INTEREST_CAPITALIZATION', origin_record_id='{TRANSACTION}',
                origin_submitter='service-account-openbank-interest' WHERE id='{JOURNAL}';""",
        )

        def incomplete_lines(change, reset):
            psql(change)
            assert capture() == {"status": "INCOMPLETE_JOURNAL_LINES"}
            psql(reset)
            assert capture()["assessment"] == "OWNER_REVIEW_REQUIRED"

        incomplete_lines(  # duplicated sequence
            f"UPDATE journal_lines SET sequence=2 WHERE journal_id='{JOURNAL}' AND sequence=3;",
            f"UPDATE journal_lines SET sequence=3 WHERE journal_id='{JOURNAL}' AND sub_account_id IS NULL "
            f"AND side='C';",
        )
        incomplete_lines(  # a GL whose currency is not the base currency
            f"""INSERT INTO gl_accounts(code,name,type,currency_code) VALUES ('FX-EUR','fixture','LIABILITY','EUR');
                UPDATE journal_lines SET gl_account_id=(SELECT id FROM gl_accounts WHERE code='FX-EUR')
                WHERE journal_id='{JOURNAL}' AND sequence=3;""",
            f"""UPDATE journal_lines SET gl_account_id=(SELECT id FROM gl_accounts WHERE code='2000')
                WHERE journal_id='{JOURNAL}' AND sequence=3;
                DELETE FROM gl_accounts WHERE code='FX-EUR';""",
        )
        incomplete_lines(  # 33 legs exceed the 32-leg bound, which the query reads one past
            f"""INSERT INTO journal_lines (journal_id, gl_account_id, side, amount, currency_code,
                    base_amount, base_currency, sequence)
                SELECT '{JOURNAL}', g.id, CASE WHEN n % 2 = 0 THEN 'D' ELSE 'C' END, 1, 'CZK', 1, 'CZK', n
                FROM generate_series(4, 33) n CROSS JOIN gl_accounts g WHERE g.code='4000';""",
            f"DELETE FROM journal_lines WHERE journal_id='{JOURNAL}' AND sequence > 3;",
        )
        psql(f"UPDATE journal_lines SET sub_account_id='{ACCOUNT}' WHERE journal_id='{JOURNAL}' AND sequence=3;")
        assert capture() == {"status": "INCOMPLETE_POCKET_SCOPE"}
        psql(f"UPDATE journal_lines SET sub_account_id=NULL WHERE journal_id='{JOURNAL}' AND sequence=3;")

        psql(f"""
            INSERT INTO journal_entries (
                transaction_id, entry_date, value_date, status, created_by, reversal_of,
                origin_kind, origin_record_id, origin_submitter, origin_reversal_of_transaction_id
            ) VALUES (gen_random_uuid(),'{ENTRY}','{ENTRY}','POSTED','{ACCOUNT}','{JOURNAL}',
                      'INTEREST_CAPITALIZATION','{ACCOUNT}','service-account-openbank-interest','{TRANSACTION}');
        """)
        reversed_journal = capture()
        assert reversed_journal["assessment"] == "EXCLUDED_REVERSAL"
        assert reversed_journal["incomingReversals"] == {
            "observedCountLowerBound": 1, "journalLinkCountLowerBound": 1,
            "transactionLinkCountLowerBound": 1, "mayHaveMore": False,
        }
        # A different row that shares the reversal's id on another date is not a reversal and
        # must not be counted.
        psql(f"""
            INSERT INTO journal_entries (id, transaction_id, entry_date, value_date, status, created_by)
            SELECT id, gen_random_uuid(), '2027-01-04', '2027-01-04', 'POSTED', '{ACCOUNT}'
            FROM journal_entries WHERE reversal_of='{JOURNAL}';
        """)
        assert capture()["incomingReversals"] == reversed_journal["incomingReversals"]
        psql(f"""DELETE FROM journal_entries WHERE entry_date='2027-01-04'
                 AND id=(SELECT id FROM journal_entries WHERE reversal_of='{JOURNAL}');""")
        # Deliberately corrupt: V12 has a reversal inherit the original entry date. A row that does
        # not, in a later partition, must still be counted, which is why the query scans by transaction.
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
        check_partition_observation(psql)
        print("Ledger evidence fixture: every classification branch, scoped access, reversals, ambiguity and partitions passed")
    finally:
        docker("rm", "-f", "-v", container)


if __name__ == "__main__":
    main()
