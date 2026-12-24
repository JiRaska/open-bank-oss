#!/usr/bin/env python3
"""protected-account-stranded-requests.py against a stand-in psql: the join and the exit codes."""

import os
import re
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("protected-account-stranded-requests.py")
ACTIVE, MERGED, GONE = (f"00000000-0000-4000-8000-00000000000{n}" for n in (1, 2, 3))

FAKE_PSQL = f"""#!{sys.executable}
import os, sys
sql = sys.stdin.read()
assert "BEGIN READ ONLY;" in sql
if sys.argv[1] == "service=" + os.environ.get("FAIL", ""):
    sys.exit(2)
if sys.argv[1] == "service=account":
    print(os.environ["REQUESTS"], end="")
else:
    for row in os.environ["PARTIES"].splitlines():
        if row.split("\\t")[0] in sql:
            print(row)
"""


class StrandedRequestsTest(unittest.TestCase):
    def run_check(self, requests, fail="", account="account"):
        with tempfile.TemporaryDirectory() as directory:
            psql = Path(directory) / "psql"
            psql.write_text(FAKE_PSQL)
            psql.chmod(psql.stat().st_mode | stat.S_IXUSR)
            environment = {
                **os.environ,
                "PATH": f"{directory}{os.pathsep}{os.environ['PATH']}",
                "REQUESTS": "".join("\t".join(row) + "\n" for row in requests),
                "PARTIES": f"{ACTIVE}\tACTIVE\n{MERGED}\tMERGED\n",
                "FAIL": fail,
            }
            return subprocess.run(
                [sys.executable, str(SCRIPT), "--account-service", account, "--party-service", "party"],
                env=environment, text=True, capture_output=True, check=False,
            )

    def test_reports_only_requests_of_merged_parties(self):
        result = self.run_check([("r-1", ACTIVE, "READY"), ("r-2", MERGED, "READY")])
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("STRANDED request=r-2 status=READY", result.stdout)
        self.assertNotIn("r-1", result.stdout)
        self.assertNotIn(MERGED, result.stdout)
        self.assertIn("in_progress=2 stranded=1 unknown_party=0", result.stdout)

    def test_party_missing_from_party_service_is_not_clean(self):
        result = self.run_check([("r-3", GONE, "READY")])
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("UNKNOWN-PARTY request=r-3", result.stdout)

    def test_clean(self):
        result = self.run_check([("r-1", ACTIVE, "READY")])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, "in_progress=1 stranded=0 unknown_party=0\n")

    def test_a_database_that_cannot_be_read_is_not_clean(self):
        for service in ("account", "party"):
            result = self.run_check([("r-1", ACTIVE, "READY")], fail=service)
            self.assertEqual(result.returncode, 2, service)
            self.assertEqual(result.stdout, "")

    def test_refuses_a_connection_string_and_a_foreign_id(self):
        self.assertEqual(self.run_check([], account="account host=elsewhere").returncode, 2)
        self.assertEqual(self.run_check([("r-1", "x'); DROP", "READY")]).returncode, 2)

    def test_final_states_match_the_migration(self):
        root = SCRIPT.parents[2]
        migrations = root / "openbank-account-service/src/main/resources/db/migration"
        declared = re.search(
            r"chk_protected_account_status CHECK \(status IN \(([^)]*)\)",
            (migrations / "V39__protected_account_requests.sql").read_text(),
        )
        self.assertLess({"ESTABLISHED", "WITHDRAWN"}, set(re.findall(r"'(\w+)'", declared.group(1))))


if __name__ == "__main__":
    unittest.main()
