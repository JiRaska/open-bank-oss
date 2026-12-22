#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""Offline tests for the broker-facing half of resolve-record-deployment-version.sh (#19403).

A scripted fake `curl` answers each broker URL from a queue (HTTP code + body, or a curl exit
code), so every case states exactly what the broker said. No network; real git repo for the
committed-pact side; the real resolver and the real selection script are executed.
"""
from __future__ import annotations

import json
import os
import pathlib
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
RESOLVER = ROOT / ".github/scripts/resolve-record-deployment-version.sh"
SELECTION = ROOT / ".github/scripts/record-deployment-selection.sh"
GATE = ROOT / ".github/scripts/can-i-deploy-gate.sh"
FREE = "openbank-free-service"        # named by no committed pact
PACTED = "openbank-ledger-service"    # consumer of a committed pact
HOLDER = "openbank-fx-service"

FAKE_CURL = r'''#!/usr/bin/env python3
import json, os, sys
url = sys.argv[-1]
key = "integrations" if url.endswith("/integrations") else "latest" if url.endswith("/latest-version") else "exact"
script_path, state_path = os.environ["FAKE_SCRIPT"], os.environ["FAKE_STATE"]
script = json.load(open(script_path))
state = json.load(open(state_path)) if os.path.exists(state_path) else {"n": {}, "log": []}
n = state["n"].get(key, 0)
state["n"][key] = n + 1
state["log"].append(key)
json.dump(state, open(state_path, "w"))
queue = script.get(key) or [{"code": 404, "body": ""}]
answer = queue[min(n, len(queue) - 1)]
if "curl_exit" in answer:
    sys.exit(answer["curl_exit"])
sys.stdout.write(answer.get("body", "") + "\nbroker-http-status:%d" % answer["code"])
'''


def integrations(*pairs):
    return json.dumps({"_embedded": {"integrations": [
        {"consumer": {"name": c}, "provider": {"name": p}} for c, p in pairs]}})


NONE_BODY = integrations(("openbank-a", "openbank-b"))
SOME_BODY = integrations(("openbank-a", FREE))


class Resolver(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._tmp = tempfile.TemporaryDirectory(prefix="rec-broker-")
        tmp = pathlib.Path(cls._tmp.name)
        cls.bin = tmp / "bin"
        cls.bin.mkdir()
        (cls.bin / "curl").write_text(FAKE_CURL)
        (cls.bin / "curl").chmod(0o755)
        cls.repo = tmp / "repo"
        (cls.repo / "pacts").mkdir(parents=True)
        (cls.repo / "pacts/pact.json").write_text(json.dumps(
            {"consumer": {"name": PACTED}, "provider": {"name": HOLDER}}))
        # run-gates.py hands each gate a private GIT_INDEX_FILE for the real checkout.
        # git -C still honours that index, so the fixture commit must drop it.
        git_env = os.environ.copy()
        for var in ("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
                    "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES"):
            git_env.pop(var, None)
        for args in (["init", "-q"], ["config", "user.email", "t@example.invalid"], ["config", "user.name", "t"],
                     ["config", "commit.gpgsign", "false"], ["add", "pacts/pact.json"], ["commit", "-qm", "base"]):
            subprocess.run(["git", "-C", str(cls.repo), *args], check=True, capture_output=True, env=git_env)
        cls.sha = subprocess.run(["git", "-C", str(cls.repo), "rev-parse", "HEAD"], check=True,
                                 capture_output=True, text=True, env=git_env).stdout.strip()
        cls.tmp = tmp

    @classmethod
    def tearDownClass(cls):
        cls._tmp.cleanup()

    def resolve(self, svc, **script):
        """Run the resolver; returns (stdout, requests-by-key)."""
        script_file, state_file = self.tmp / "script.json", self.tmp / "state.json"
        script_file.write_text(json.dumps(script))
        state_file.unlink(missing_ok=True)
        env = dict(os.environ, PATH=f"{self.bin}:{os.environ['PATH']}", FAKE_SCRIPT=str(script_file),
                   FAKE_STATE=str(state_file), PACT_BROKER_URL="https://broker.invalid", PACT_BROKER_USERNAME="u",
                   PACT_BROKER_PASSWORD="p", GH_REPO="x/y", BROKER_RETRY_SLEEP="0", BROKER_ATTEMPTS="3")
        for var in ("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
                    "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES"):
            env.pop(var, None)
        result = subprocess.run(["bash", str(RESOLVER), svc, self.sha], cwd=self.repo, env=env,
                                capture_output=True, text=True, timeout=60, check=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        log = json.loads(state_file.read_text())["log"] if state_file.exists() else []
        return result.stdout.strip(), {k: log.count(k) for k in set(log)}

    def select(self, svc, sel):
        result = subprocess.run(["bash", str(SELECTION), svc, self.sha, sel], capture_output=True, text=True, check=False)
        return result.returncode, result.stdout

    # -- part 1: a failed request is not "no version"
    def test_exact_5xx_is_retried_then_reported_unreadable_with_the_code(self):
        out, calls = self.resolve(PACTED, exact=[{"code": 503}])
        self.assertEqual(out, "unreadable:http-503")
        self.assertEqual(calls, {"exact": 3})
        self.assertEqual(self.select(PACTED, out)[0], 1)

    def test_exact_timeout_is_reported_with_the_curl_exit_code(self):
        out, calls = self.resolve(PACTED, exact=[{"curl_exit": 28}])
        self.assertEqual((out, calls), ("unreadable:curl-28", {"exact": 3}))
        self.assertEqual(self.select(PACTED, out)[0], 1)

    def test_a_transient_failure_then_200_is_exact(self):
        out, calls = self.resolve(PACTED, exact=[{"code": 502}, {"curl_exit": 28}, {"code": 200}])
        self.assertEqual((out, calls), (f"exact:{self.sha}", {"exact": 3}))

    def test_404_is_an_answer_not_retried(self):
        out, calls = self.resolve(PACTED, exact=[{"code": 404}], latest=[{"code": 404}])
        self.assertEqual((out, calls.get("exact")), ("none", 1))

    def test_latest_version_equal_to_deployed_asks_for_the_exact_version_again(self):
        out, calls = self.resolve(PACTED, exact=[{"code": 404}, {"code": 200}],
                                  latest=[{"code": 200, "body": json.dumps({"number": self.sha})}])
        self.assertEqual((out, calls["exact"]), (f"exact:{self.sha}", 2))

    def test_latest_version_equal_to_deployed_but_exact_still_404_is_not_none(self):
        out, _ = self.resolve(PACTED, exact=[{"code": 404}],
                              latest=[{"code": 200, "body": json.dumps({"number": self.sha})}])
        self.assertTrue(out.startswith("unreadable:"), out)
        self.assertEqual(self.select(PACTED, out)[0], 1)

    def test_latest_version_5xx_is_unreadable_not_none(self):
        out, _ = self.resolve(PACTED, exact=[{"code": 404}], latest=[{"code": 500}])
        self.assertEqual(out, "unreadable:http-500")

    # -- the real "nothing published" case still fails (#16961)
    def test_nothing_published_is_still_none_and_still_fails(self):
        out, _ = self.resolve(PACTED, exact=[{"code": 404}], latest=[{"code": 404}], integrations=[{"code": 200, "body": NONE_BODY}])
        self.assertEqual(out, "none")
        rc, text = self.select(PACTED, out)
        self.assertEqual(rc, 1)
        for part in ("only CONSUMES contracts", "publishes its pacts at", "has no providerPactTest",
                     "check the run's publish step", "re-run this workflow"):
            self.assertIn(part, text)
        self.assertNotIn("does not publish", text)

    # -- part 2: contract-free
    def test_contract_free_service_is_nocontract_and_a_success(self):
        out, calls = self.resolve(FREE, exact=[{"code": 404}], integrations=[{"code": 200, "body": NONE_BODY}])
        self.assertEqual(out, "nocontract")
        self.assertNotIn("latest", calls)
        rc, text = self.select(FREE, out)
        self.assertEqual(rc, 3)
        self.assertIn("no contracts, nothing to record", text)

    def test_contract_free_with_an_unreadable_broker_is_never_contract_free(self):
        for answer, expected in (({"code": 503}, "unreadable:http-503"), ({"curl_exit": 28}, "unreadable:curl-28")):
            with self.subTest(answer=answer):
                out, calls = self.resolve(FREE, exact=[{"code": 404}], integrations=[answer])
                self.assertEqual(out, expected)
                self.assertEqual(calls["integrations"], 3)
                self.assertEqual(self.select(FREE, out)[0], 1)

    def test_malformed_integrations_answer_is_not_contract_free(self):
        for body in ('{"integrations": 1}', "<html>", "[]", NONE_BODY + " trailing-garbage"):
            with self.subTest(body=body):
                out, _ = self.resolve(FREE, exact=[{"code": 404}], integrations=[{"code": 200, "body": body}])
                self.assertNotEqual(out, "nocontract")
                self.assertTrue(out.startswith("unreadable:"), out)

    def test_a_broker_integration_for_the_service_is_not_contract_free(self):
        out, _ = self.resolve(FREE, exact=[{"code": 404}], latest=[{"code": 404}],
                              integrations=[{"code": 200, "body": SOME_BODY}])
        self.assertEqual(out, "none")
        self.assertEqual(self.select(FREE, out)[0], 1)

    def test_a_committed_pact_is_not_contract_free_even_if_the_broker_is_empty(self):
        out, calls = self.resolve(PACTED, exact=[{"code": 404}], latest=[{"code": 404}],
                                  integrations=[{"code": 200, "body": NONE_BODY}])
        self.assertEqual(out, "none")
        self.assertNotIn("integrations", calls)

    def test_an_unreadable_commit_tree_is_not_contract_free(self):
        script_file, state_file = self.tmp / "script.json", self.tmp / "state.json"
        script_file.write_text(json.dumps({"exact": [{"code": 404}], "latest": [{"code": 404}],
                                           "integrations": [{"code": 200, "body": NONE_BODY}]}))
        state_file.unlink(missing_ok=True)
        env = dict(os.environ, PATH=f"{self.bin}:{os.environ['PATH']}", FAKE_SCRIPT=str(script_file),
                   FAKE_STATE=str(state_file), PACT_BROKER_URL="https://broker.invalid", PACT_BROKER_USERNAME="u",
                   PACT_BROKER_PASSWORD="p", GH_REPO="x/y", BROKER_RETRY_SLEEP="0")
        result = subprocess.run(["bash", str(RESOLVER), FREE, "f" * 40], cwd=self.repo, env=env,
                                capture_output=True, text=True, timeout=60, check=False)
        self.assertEqual(result.stdout.strip(), "none")

    # -- one predicate in two places must not drift
    def test_integrations_predicate_agrees_with_the_gate_for_every_body(self):
        source = GATE.read_text()
        functions = source[source.index("broker_body_shape() {"):source.index("# The contract-free verdict, shared")]
        bodies = [NONE_BODY, NONE_BODY + " trailing-garbage", SOME_BODY, integrations((FREE, "openbank-b")), integrations(), '{"integrations":1}',
                  "[]", "<html>", '{"_embedded":{"integrations":"x"}}']
        for body in bodies:
            with self.subTest(body=body[:40]):
                script_file, state_file = self.tmp / "script.json", self.tmp / "state.json"
                script_file.write_text(json.dumps({"integrations": [{"code": 200, "body": body}], "exact": [{"code": 404}],
                                                   "latest": [{"code": 404}]}))
                state_file.unlink(missing_ok=True)
                env = dict(os.environ, PATH=f"{self.bin}:{os.environ['PATH']}", FAKE_SCRIPT=str(script_file),
                           FAKE_STATE=str(state_file), PACT_BROKER_URL="https://broker.invalid",
                           PACT_BROKER_USERNAME="u", PACT_BROKER_PASSWORD="p")
                gate = subprocess.run(["bash", "-c", functions + f'\nbroker_integrations_naming {FREE} 2>/dev/null | tail -1'],
                                      env=env, capture_output=True, text=True, check=False).stdout.strip()
                state_file.unlink(missing_ok=True)
                mine, _ = self.resolve(FREE, exact=[{"code": 404}], latest=[{"code": 404}],
                                       integrations=[{"code": 200, "body": body}])
                self.assertEqual(gate == "none", mine == "nocontract", (gate, mine))


if __name__ == "__main__":
    unittest.main(verbosity=2)
