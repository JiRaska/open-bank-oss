# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

"""Run k6 against loopback HTTP fixtures for the schedule's retry and proof controls."""

import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from urllib.parse import parse_qs, urlsplit
import uuid

import yaml


SOURCE = "00000000-0000-4000-8000-000000000012"
TARGET = "00000000-0000-4000-8000-000000000013"
JOURNEY = (Path(__file__).resolve().parents[2] / "gitops/components/sandbox-synthetic-transfer/cronjob.yaml")
SERVICE_BINDINGS = (Path(__file__).resolve().parents[2]
                    / "gitops/components/sandbox-synthetic-transfer/service-bindings-externalsecrets.yaml")
ACCOUNT_ROLLOUT = (Path(__file__).resolve().parents[2]
                   / "gitops/components/accounts/account-service.yaml")
CUSTOMER_EDGE = (Path(__file__).resolve().parents[2]
                 / "gitops/components/customer-edge/customer-edge.yaml")
KEYCLOAK_REALM = (Path(__file__).resolve().parents[2]
                  / "gitops/components/keycloak/realm-template.json")
ACCOUNT_SCOPE = "journey-synthetic-transfer-account-scope"
# 2026-07-15T22:02Z falls on July 16 in the Prague booking calendar.
BANK_DAY = "2026-07-16"


class SyntheticTransferAccountBindingTest(unittest.TestCase):
    def test_account_party_projection_matches_rollout_secret_reference(self):
        bindings = [doc for doc in yaml.safe_load_all(SERVICE_BINDINGS.read_text())
                    if doc["metadata"]["name"] == ACCOUNT_SCOPE]
        self.assertEqual(len(bindings), 1, "Account's optional Secret reference needs a declared projection")
        binding = bindings[0]
        self.assertEqual(binding["kind"], "ExternalSecret")
        self.assertEqual(binding["metadata"]["namespace"], "accounts")
        self.assertEqual(binding["spec"]["target"]["name"], ACCOUNT_SCOPE)
        self.assertEqual(binding["spec"]["data"], [{
            "secretKey": "party-id",
            "remoteRef": {"key": "synthetic-transfer/service-binding", "property": "party_id"},
        }])

        rollout = next(doc for doc in yaml.safe_load_all(ACCOUNT_ROLLOUT.read_text())
                       if doc.get("kind") == "Rollout")
        references = [env for container in rollout["spec"]["template"]["spec"]["containers"]
                      for env in container.get("env", [])
                      if env["name"] == "OPENBANK_WELCOME_BONUS_EXCLUDED_PARTY_ID"]
        self.assertEqual(references, [{
            "name": "OPENBANK_WELCOME_BONUS_EXCLUDED_PARTY_ID",
            "valueFrom": {"secretKeyRef": {"name": ACCOUNT_SCOPE, "key": "party-id", "optional": True}},
        }])


class SyntheticTransferDeploymentContractTest(unittest.TestCase):
    def test_customer_edge_trusts_exactly_the_retail_and_transfer_principals(self):
        env = [env for doc in yaml.safe_load_all(CUSTOMER_EDGE.read_text())
               for container in doc.get("spec", {}).get("template", {}).get("spec", {}).get("containers", [])
               for env in container.get("env", [])
               if env["name"] == "OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS"]
        self.assertEqual(len(env), 1)
        self.assertEqual(set(env[0]["value"].split(",")), {
            "service-account-openbank-synthetic-retail",
            "service-account-openbank-synthetic-transfer",
        })

    def test_verifier_template_grants_only_role_api(self):
        realm = json.loads(KEYCLOAK_REALM.read_text())
        client = "openbank-synthetic-transfer-verifier"
        mappings = [mapping for mapping in realm["scopeMappings"] if mapping.get("client") == client]
        users = [user for user in realm["users"] if user.get("serviceAccountClientId") == client]
        self.assertEqual(mappings, [{"client": client, "roles": ["ROLE_API"]}])
        self.assertEqual(len(users), 1)
        self.assertEqual(users[0]["realmRoles"], ["ROLE_API"])

    def test_k6_image_digest_matches_the_declared_tag(self):
        cronjob = next(doc for doc in yaml.safe_load_all(JOURNEY.read_text())
                       if doc.get("kind") == "CronJob")
        containers = cronjob["spec"]["jobTemplate"]["spec"]["template"]["spec"]["containers"]
        image = next(container["image"] for container in containers if container["name"] == "k6")
        self.assertEqual(
            image,
            "docker.io/grafana/k6:2.3.0@sha256:2dd4756ec6e14e62778916e1eb850108e4b499304c02df56760fa0bdb0fba0b8",
        )


class FixtureHandler(BaseHTTPRequestHandler):
    def reply(self, code, body):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        if self.path in {"/customer-token", "/ledger-token"}:
            expected = ("openbank-synthetic-transfer" if self.path == "/customer-token"
                        else "openbank-synthetic-transfer-verifier")
            self.reply(200 if parse_qs(body.decode()).get("client_id") == [expected] else 403,
                       {"access_token": expected})
            return
        if not self.customer_call() or self.path != "/customer/v1/synthetic/transfers":
            self.reply(403, {})
            return
        self.server.submits += 1
        request = json.loads(body)
        self.server.assert_only_fixture_fields = set(request) == {"runDate", "direction"}
        if request.get("runDate") != self.server.bank_day:
            self.reply(400, {})
            return
        direction = request["direction"]
        row = self.server.rows.get(direction)
        if row is None:
            source, target = (SOURCE, TARGET) if direction == "OUTBOUND" else (TARGET, SOURCE)
            row = {
                "id": str(uuid.uuid4()), "description": "Synthetic transfer canary", "type": "TRANSFER",
                "sourceAccountId": source, "targetAccountId": target, "amount": "0.01",
                "currencyCode": "CZK", "valueDate": request["runDate"], "status": "COMPLETED",
            }
            self.server.rows[direction] = row
            self.server.journal_ids[row["id"]] = str(uuid.uuid4())
            self.server.balances[source] -= 1
            self.server.balances[target] += 1
            if self.server.ambiguous and direction == "OUTBOUND":
                self.reply(503, {})
                return
        self.reply(201, {"id": row["id"]})

    def do_GET(self):
        path = urlsplit(self.path).path
        if path.startswith("/api/v1/journals/synthetic/transactions/"):
            if self.headers.get("Authorization") != "Bearer openbank-synthetic-transfer-verifier":
                self.reply(403, {})
                return
            transaction_id = path.rsplit("/", 1)[-1]
            rows = [row for row in self.server.rows.values() if row["id"] == transaction_id]
            if not rows:
                self.reply(404, {})
                return
            row = rows[0]
            self.reply(200, {
                "journalId": self.server.journal_ids[transaction_id], "transactionId": transaction_id,
                "debitAccountId": row["sourceAccountId"], "creditAccountId": row["targetAccountId"],
                "valueDate": row["valueDate"], "amountMinor": 1, "currency": "CZK", "postingCount": 1,
                "synthetic": self.server.synthetic_proof,
            })
        elif not self.customer_call():
            self.reply(403, {})
        elif path == "/customer/v1/synthetic/transfers":
            date = "2026-07-17" if self.server.cross_midnight and "OUTBOUND" in self.server.rows else self.server.bank_day
            self.reply(200, {"runDate": date})
        elif path == "/customer/v1/transactions":
            self.reply(200, {"data": list(self.server.rows.values())})
        elif path.startswith("/customer/v1/balances/"):
            account = path.rsplit("/", 1)[-1]
            self.reply(200, {"balances": [{
                "accountId": account, "currency": "CZK",
                "bookedAmount": f"{self.server.balances[account] / 100:.2f}",
            }]})
        else:
            self.reply(404, {})

    def customer_call(self):
        return (self.headers.get("Authorization") == "Bearer openbank-synthetic-transfer"
                and self.headers.get("x-openbank-synthetic") == "true")

    def log_message(self, _format, *_args):
        pass


@unittest.skipUnless(shutil.which("k6"), "k6 is required for the loopback journey")
class ScheduledTransferTest(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), FixtureHandler)
        self.server.ambiguous = True
        self.server.bank_day = BANK_DAY
        self.server.cross_midnight = False
        self.server.synthetic_proof = True
        self.server.rows = {}
        self.server.journal_ids = {}
        self.server.balances = {SOURCE: 100, TARGET: 0}
        self.server.submits = 0
        self.thread = Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self.close_fixture)

    def close_fixture(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)

    def run_journey(self, *, ledger_proxy_enabled=False):
        base = f"http://127.0.0.1:{self.server.server_port}"
        with TemporaryDirectory(prefix="openbank-k6-fixture-") as workdir:
            script = Path(workdir) / "journey.js"
            config = next(doc for doc in yaml.safe_load_all(JOURNEY.read_text())
                          if doc.get("kind") == "ConfigMap")
            script.write_text(config["data"]["journey.js"])
            return subprocess.run(
                [shutil.which("k6"), "run", "--quiet", "--no-usage-report", str(script)],
                cwd=workdir,
                env=dict(CUSTOMER_BASE=base, LEDGER_BASE=base,
                         CUSTOMER_TOKEN_URL=base + "/customer-token", LEDGER_TOKEN_URL=base + "/ledger-token",
                         CUSTOMER_CLIENT_SECRET="loopback-test", LEDGER_CLIENT_SECRET="loopback-test",
                         FIXTURE_SOURCE_ACCOUNT=SOURCE, FIXTURE_TARGET_ACCOUNT=TARGET,
                         FIXTURE_SOURCE_BOOKED_CZK="1.00", FIXTURE_TARGET_BOOKED_CZK="0.00",
                         LEDGER_PROXY_ENABLED="true" if ledger_proxy_enabled else "false"),
                capture_output=True, text=True, timeout=20, check=False,
            )

    def test_deployed_mode_refuses_other_ledger_ports_before_any_transfer(self):
        run = self.run_journey(ledger_proxy_enabled=True)
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("unexpected Ledger proxy endpoint", run.stderr)
        self.assertEqual(self.server.submits, 0)

    def test_timeout_replay_and_same_day_rerun_book_only_the_two_directions(self):
        run = self.run_journey()
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertEqual(self.server.submits, 3)
        self.assertTrue(self.server.assert_only_fixture_fields)
        self.assertEqual(len(self.server.journal_ids), 2)
        self.assertEqual({row["valueDate"] for row in self.server.rows.values()}, {BANK_DAY})
        self.assertEqual(self.server.balances, {SOURCE: 100, TARGET: 0})

        replay = self.run_journey()
        self.assertEqual(replay.returncode, 0, replay.stdout + replay.stderr)
        self.assertEqual(self.server.submits, 3)
        self.assertEqual(len(self.server.journal_ids), 2)

    def test_non_synthetic_journal_stops_before_return(self):
        self.server.synthetic_proof = False
        run = self.run_journey()
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("fixture ledger proof differs", run.stderr)
        self.assertEqual(set(self.server.rows), {"OUTBOUND"})

    def test_bank_midnight_after_forward_reports_incomplete_compensation(self):
        self.server.ambiguous = False
        self.server.cross_midnight = True
        run = self.run_journey()
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("fixture bank date changed before submission", run.stderr)
        outbound = self.server.rows["OUTBOUND"]["id"]
        self.assertIn(f"fixture compensation unproven for bank date {BANK_DAY}, outbound {outbound}", run.stderr)
        self.assertEqual(set(self.server.rows), {"OUTBOUND"})
        self.assertEqual(self.server.submits, 1)
