"""Opt-in contract test against the exact tracked DDL in owned disposable PostgreSQL."""

import hashlib
import json
import runpy
import subprocess
import time
import uuid
from decimal import Decimal
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
IMAGE = (
    "postgres@sha256:38fc304aa5b136f221507ef048367b45c83eb46f171b72bb944de128966a79d6"
)
FIXTURES = runpy.run_path(
    str(REPO / ".github/scripts/tests/test_historical_backfill_plan.py")
)
ACCOUNT, JOURNAL = (FIXTURES[key] for key in ("ACCOUNT", "JOURNAL"))
PARAMETERS = {
    "source_schema": "public",
    "account_id": ACCOUNT,
    "journal_id": JOURNAL,
    "currency": "CZK",
    "ledger_entry_date": FIXTURES["ENTRY"],
    "window_from": "2026-08-01",
    "window_to": "2026-08-31",
}
BEGIN = "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n"


def docker(*args, data=None, check=True):
    return subprocess.run(
        ("docker", *args), input=data, capture_output=True, text=True, check=check
    )


def check_pair(psql, name, table, hidden_column, projection_sql, projection_role):
    pair_sql = (HERE / f"{name}-pair.sql").read_text()
    owner_role = "SET ROLE fixture_pair_reader;\n"

    def run(query, role, **overrides):
        params = "".join(
            f"\\set {key} '{value}'\n"
            for key, value in (PARAMETERS | overrides).items()
        )
        return psql(role + params + query).removesuffix("\n")

    baseline = run(projection_sql, projection_role)
    try:
        run(pair_sql, "\\set VERBOSITY verbose\n" + projection_role)
    except subprocess.CalledProcessError as error:
        assert not error.stdout
        assert "42501" in error.stderr, error.stderr
    else:
        raise AssertionError("projection-only role obtained a full source row")

    pair = json.loads(run(pair_sql, owner_role))
    assert set(pair) == {"status", "originalRecord", "projectionDocument"}
    assert pair["status"] == "PAIR_EXTRACTED"
    assert pair["projectionDocument"] == baseline
    expected = psql(
        owner_role + f"SELECT to_jsonb(source_row)::text FROM {table} AS source_row;"
    ).removesuffix("\n")
    assert pair["originalRecord"] == expected
    assert hidden_column in json.loads(pair["originalRecord"])
    assert json.loads(run(pair_sql, owner_role, currency="EUR")) == {
        "status": "INCOMPLETE_MISSING"
    }
    assert json.loads(run(pair_sql, owner_role, window_to="2026-08-30")) == {
        "status": "INCOMPLETE_WINDOW"
    }
    # The transaction must refuse writes: append a write before COMMIT and run as the superuser,
    # so a missing READ ONLY cannot hide behind a privilege error.
    write_attempt = pair_sql.replace("COMMIT;", f"UPDATE public.{table} SET id = id;\nCOMMIT;")
    assert write_attempt != pair_sql
    try:
        run(write_attempt, "\\set VERBOSITY verbose\n")
    except subprocess.CalledProcessError as error:
        assert "25006" in error.stderr, error.stderr
    else:
        raise AssertionError("paired query transaction accepted a write")
    # The timeouts must be in force inside the transaction that reads the row.
    settings = pair_sql.replace(
        "COMMIT;",
        "SELECT current_setting('statement_timeout') || ' ' || current_setting('lock_timeout') || ' '"
        " || current_setting('idle_in_transaction_session_timeout');\nCOMMIT;",
    )
    assert settings != pair_sql
    assert run(settings, owner_role).splitlines()[-1] == "10s 2s 10s"
    # Every relation must be qualified: with an empty search path an unqualified one fails.
    try:
        run(pair_sql, owner_role, source_schema="pg_catalog")
    except subprocess.CalledProcessError as error:
        assert "42P01" in error.stderr or "does not exist" in error.stderr, error.stderr
    else:
        raise AssertionError("paired query read a relation outside source_schema")
    return lambda: json.loads(run(pair_sql, owner_role))


def main():
    name = "historical-owner-export-" + uuid.uuid4().hex[:12]
    container = docker(
        "run",
        "-d",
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

        def psql(sql):
            return docker(
                "exec",
                "-i",
                container,
                "psql",
                "-XqAt",
                "-U",
                "postgres",
                "--set=ON_ERROR_STOP=1",
                data=sql,
            ).stdout

        def execute_file(service, filename):
            path = (
                REPO
                / f"openbank-{service}-service/src/main/resources/db/migration"
                / filename
            )
            psql(path.read_text())

        execute_file("statement", "V2__account_registry.sql")
        execute_file("billing", "V1__init_billing.sql")
        execute_file("billing", "V4__add_fee_reversal.sql")
        execute_file("billing", "V9__account_product_revision_pin.sql")
        execute_file("interest", "V1__init_interest.sql")
        execute_file("interest", "V3__withholding_tax.sql")
        execute_file("interest", "V6__one_capitalization_per_period.sql")
        psql(f"""
            CREATE ROLE fixture_reader;
            CREATE ROLE fixture_pair_reader;
            GRANT SELECT ON assessed_fee, interest_capitalizations TO fixture_pair_reader;
            GRANT SELECT (account_id) ON account_registry TO fixture_reader;
            GRANT SELECT (id, account_id, currency, journal_id, idempotency_key, fee_name,
                          charged_amount, posting_status, waived, reversal_journal_id)
                ON assessed_fee TO fixture_reader;
            INSERT INTO account_registry (account_id, party_id, currency)
              SELECT ('00000000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid,
                     '00000000-0000-4000-9000-000000000001', 'CZK'
                FROM generate_series(1, 1002) n;
            ANALYZE account_registry;
            INSERT INTO billing_cycle_assessment (cycle_id, account_id, currency)
                VALUES ('fixture-cycle', '{ACCOUNT}', 'CZK');
            INSERT INTO assessed_fee (
                id, assessment_id, cycle_id, account_id, fee_id, fee_name, currency,
                charged_amount, waive_reason, idempotency_key, posting_status, journal_id
            ) SELECT '{FIXTURES["RECEIPT"]}', id, cycle_id, account_id, 'fee',
                'Synthetic fee', currency, 12.0000, '', 'fixture-fee-idempotency', 'POSTED', '{JOURNAL}'
                FROM billing_cycle_assessment;
        """)
        registry = (HERE / "statement-registry.sql").read_text()
        role = "SET ROLE fixture_reader;\n"
        first_param = "\\set after_account_id ''\n"
        incomplete = json.loads(psql(role + first_param + registry))
        assert incomplete == {
            "status": "INCOMPLETE_SESSION",
            "inventoryComplete": False,
        }
        next_param = "\\set after_account_id '00000000-0000-4000-8000-000000001000'\n"
        first, final = map(
            json.loads,
            psql(
                role
                + BEGIN
                + first_param
                + registry
                + next_param
                + registry
                + "ROLLBACK;\n"
            ).splitlines(),
        )
        assert (
            first["status"] == "MORE_PAGES" and len(first["registryAccounts"]) == 1000
        )
        assert first["registryAccounts"][0] == ACCOUNT
        assert first["nextAfterAccountId"] == final["requestedAfterAccountId"]
        assert (
            final["status"] == "REGISTRY_SNAPSHOT_END"
            and len(final["registryAccounts"]) == 2
        )
        assert final["nextAfterAccountId"] is None
        assert first["snapshotFingerprint"] == final["snapshotFingerprint"]
        assert first["inventoryComplete"] is final["inventoryComplete"] is False
        assert "9000-000000000001" not in json.dumps([first, final])
        query = registry[registry.index("WITH input AS") :]
        explain = json.loads(
            psql(
                role
                + BEGIN
                + next_param
                + "EXPLAIN (FORMAT JSON)\n"
                + query
                + "ROLLBACK;\n"
            )
        )

        def nested(plan):
            yield plan
            for child in plan.get("Plans", []):
                yield from nested(child)

        assert any(
            node.get("Index Name") == "account_registry_pkey"
            and "account_id >" in node.get("Index Cond", "")
            for node in nested(explain[0]["Plan"])
        ), [
            (
                node.get("Node Type"),
                node.get("Index Name"),
                node.get("Index Cond"),
                node.get("Filter"),
            )
            for node in nested(explain[0]["Plan"])
        ]

        receipt_sql = (HERE / "billing-assessed-receipt.sql").read_text()

        def assessed(**overrides):
            params = "".join(
                f"\\set {key} '{value}'\n"
                for key, value in (PARAMETERS | overrides).items()
            )
            return json.loads(psql(role + params + receipt_sql), parse_float=Decimal)

        assessed_pair = check_pair(
            psql, "billing-assessed-receipt", "assessed_fee", "fee_id", receipt_sql, role
        )
        extracted = assessed()
        assert extracted["status"] == "RECEIPT_EXTRACTED"
        (receipt,) = extracted["producerReceipts"]
        assert str(receipt["facts"]["chargedAmount"]) == "12.0000"
        facts = receipt["facts"]
        # PostgreSQL JSONB object order uses key byte length, then unsigned byte order.
        keys = sorted(facts, key=lambda key: (len(key), key))
        preimage = (
            "{"
            + ", ".join(
                f"{json.dumps(key)}: "
                + (
                    str(facts[key])
                    if isinstance(facts[key], Decimal)
                    else json.dumps(facts[key])
                )
                for key in keys
            )
            + "}"
        )
        assert (
            receipt["sourceDigest"]
            == hashlib.sha256(preimage.encode("UTF8")).hexdigest()
        )
        capture = FIXTURES["fixture"](billing=True)
        capture["producerReceipts"] = [receipt]
        assert FIXTURES["plan"](capture)["counts"] == {"ready_for_owner_review": 1}
        assert assessed(window_to="2026-08-30") == {"status": "INCOMPLETE_WINDOW"}
        assert assessed(currency="EUR") == {"status": "INCOMPLETE_MISSING"}
        psql(
            f"UPDATE assessed_fee SET posting_status='REVERSED', reversal_journal_id='{ACCOUNT}';"
        )
        capture["producerReceipts"] = assessed()["producerReceipts"]
        assert FIXTURES["plan"](capture)["counts"] == {"producer_evidence_review": 1}
        psql("""
            INSERT INTO assessed_fee (
                assessment_id, cycle_id, account_id, fee_id, fee_name, currency,
                charged_amount, waive_reason, idempotency_key, posting_status, journal_id
            ) SELECT assessment_id, cycle_id, account_id, 'other-fee', fee_name, currency,
                charged_amount, waive_reason, 'duplicate-journal-idempotency', posting_status, journal_id
                FROM assessed_fee;
        """)
        assert assessed() == {"status": "INCOMPLETE_AMBIGUOUS"}
        assert assessed_pair() == {"status": "INCOMPLETE_AMBIGUOUS"}
        interest_sql = (HERE / "interest-capitalization-receipt.sql").read_text()

        def capitalization(**overrides):
            params = "".join(
                f"\\set {key} '{value}'\n"
                for key, value in (PARAMETERS | overrides).items()
            )
            return json.loads(psql(role + params + interest_sql), parse_float=Decimal)

        psql(f"""
            GRANT SELECT (id, account_id, currency, ledger_entry_id, product_id,
                          period_from, period_to, capitalized_amount)
                ON interest_capitalizations TO fixture_reader;
            INSERT INTO interest_capitalizations (
                id, account_id, product_id, period_from, period_to, total_accrued,
                capitalized_amount, currency, ledger_entry_id
            ) VALUES ('{FIXTURES["RECEIPT"]}', '{ACCOUNT}', 'fixture-product',
                      '2026-08-01', '2026-08-31', 14.500000, 12.0000, 'CZK', '{JOURNAL}');
        """)
        capitalization_pair = check_pair(
            psql, "interest-capitalization-receipt", "interest_capitalizations",
            "total_accrued", interest_sql, role
        )
        extracted = capitalization()
        assert extracted["status"] == "RECEIPT_EXTRACTED"
        (receipt,) = extracted["producerReceipts"]
        assert str(receipt["facts"]["netAmount"]) == "12.0000"
        assert "totalAccrued" not in receipt["facts"]
        capture = FIXTURES["fixture"]()
        capture["producerReceipts"] = [receipt]
        assert FIXTURES["plan"](capture)["counts"] == {"ready_for_owner_review": 1}
        assert capitalization(window_to="2026-08-30") == {"status": "INCOMPLETE_WINDOW"}
        assert capitalization(currency="EUR") == {"status": "INCOMPLETE_MISSING"}
        psql("""
            INSERT INTO interest_capitalizations (
                account_id, product_id, period_from, period_to, total_accrued,
                capitalized_amount, currency, ledger_entry_id
            ) SELECT account_id, 'other-product', period_from, period_to, total_accrued,
                     capitalized_amount, currency, ledger_entry_id FROM interest_capitalizations;
        """)
        assert capitalization() == {"status": "INCOMPLETE_AMBIGUOUS"}
        assert capitalization_pair() == {"status": "INCOMPLETE_AMBIGUOUS"}
        print(
            "Owner-export fixture: read-only pages, column scope, digest, validator, reversal and paired-export checks passed"
        )
    finally:
        docker("rm", "-f", container)
    assert not docker("ps", "-aq", "--filter", f"id={container}").stdout.strip()


if __name__ == "__main__":
    main()
