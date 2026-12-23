"""Evaluate the real build `runs-on` expression: only allowlisted services' same-repo PRs reach the PR pool."""
# SPDX-License-Identifier: Apache-2.0
import json
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[3]
WORKFLOWS = (".github/workflows/_service-ci-build.yml", ".github/workflows/_service-ci-pr.yml")
REPO = "JiRaska/open-bank-oss"
POOL = "openbank-pr"

TOKEN = re.compile(r"\s*(\|\||&&|==|!=|!|\(|\)|,|'(?:[^']|'')*'|[A-Za-z_][\w.\-]*)")


def tokenize(text):
    pos, out = 0, []
    text = text.strip()
    while pos < len(text):
        match = TOKEN.match(text, pos)
        if not match:
            raise ValueError(f"unexpected expression text at {text[pos:pos + 20]!r}")
        out.append(match.group(1))
        pos = match.end()
    return out


class Expr:
    """Minimal GitHub Actions expression evaluator for the operators this runs-on uses."""

    def __init__(self, text, context):
        self.tokens, self.i, self.ctx = tokenize(text), 0, context

    def peek(self):
        return self.tokens[self.i] if self.i < len(self.tokens) else None

    def take(self, expected=None):
        token = self.tokens[self.i]
        if expected is not None and token != expected:
            raise ValueError(f"expected {expected!r}, got {token!r}")
        self.i += 1
        return token

    def evaluate(self):
        value = self.or_()
        if self.peek() is not None:
            raise ValueError(f"trailing token {self.peek()!r}")
        return value

    def or_(self):
        value = self.and_()
        while self.peek() == "||":
            self.take()
            right = self.and_()
            value = value if value else right
        return value

    def and_(self):
        value = self.eq()
        while self.peek() == "&&":
            self.take()
            right = self.eq()
            value = right if value else value
        return value

    def eq(self):
        value = self.unary()
        while self.peek() in ("==", "!="):
            op, right = self.take(), self.unary()
            value = (value == right) if op == "==" else (value != right)
        return value

    def unary(self):
        if self.peek() == "!":
            self.take()
            return not self.unary()
        return self.primary()

    def primary(self):
        token = self.take()
        if token == "(":
            value = self.or_()
            self.take(")")
            return value
        if token.startswith("'"):
            return token[1:-1].replace("''", "'")
        if self.peek() == "(":
            self.take("(")
            args = [self.or_()]
            while self.peek() == ",":
                self.take()
                args.append(self.or_())
            self.take(")")
            if token == "fromJSON":
                return json.loads(args[0])
            if token == "contains":
                haystack, needle = args
                return needle in haystack if isinstance(haystack, list) else str(needle).lower() in str(haystack).lower()
            raise ValueError(f"unsupported function {token}")
        value = self.ctx
        for part in token.split("."):
            value = value.get(part, "") if isinstance(value, dict) else ""
        return value


def runs_on(path):
    job = yaml.safe_load((ROOT / path).read_text())["jobs"]["build"]
    raw = job["runs-on"].strip()
    assert raw.startswith("${{") and raw.endswith("}}"), raw
    return raw[3:-2]


def context(service, variables, event="pull_request", head_repo=REPO, ref="refs/pull/1/merge"):
    return {
        "inputs": {"service": service, "ref": ""},
        "vars": variables,
        "github": {
            "event_name": event,
            "repository": REPO,
            "ref": ref,
            "event": {"pull_request": {"head": {"repo": {"full_name": head_repo}}}},
        },
    }


LEDGER = "openbank-ledger-service"
ALLOW = {"PR_RUNNER_POOL": POOL, "PR_RUNNER_SERVICES": json.dumps([LEDGER])}


class PrRunnerPoolRoutingTest(unittest.TestCase):
    def route(self, path, **kwargs):
        return Expr(runs_on(path), context(**kwargs)).evaluate()

    def test_allowlisted_service_same_repo_pr_routes_to_pool(self):
        for path in WORKFLOWS:
            self.assertEqual(self.route(path, service=LEDGER, variables=ALLOW), POOL, path)

    def test_must_not_route(self):
        cases = {
            "service not in allowlist": dict(service="openbank-fx-service", variables=ALLOW),
            "services unset": dict(service=LEDGER, variables={"PR_RUNNER_POOL": POOL}),
            "services empty string": dict(service=LEDGER, variables={"PR_RUNNER_POOL": POOL, "PR_RUNNER_SERVICES": ""}),
            "services empty array": dict(service=LEDGER, variables={"PR_RUNNER_POOL": POOL, "PR_RUNNER_SERVICES": "[]"}),
            "pool unset": dict(service=LEDGER, variables={"PR_RUNNER_SERVICES": json.dumps([LEDGER])}),
            "both unset": dict(service=LEDGER, variables={}),
            "privileged label": dict(service=LEDGER, variables={**ALLOW, "PR_RUNNER_POOL": "openbank-mini"}),
            "build pool label": dict(service=LEDGER, variables={**ALLOW, "PR_RUNNER_POOL": "openbank-build"}),
            "fork PR": dict(service=LEDGER, variables=ALLOW, head_repo="someone/open-bank-oss"),
            "push to main": dict(service=LEDGER, variables=ALLOW, event="push", ref="refs/heads/main"),
            "schedule": dict(service=LEDGER, variables=ALLOW, event="schedule", ref="refs/heads/main"),
            "dispatch": dict(service=LEDGER, variables=ALLOW, event="workflow_dispatch", ref="refs/heads/main"),
        }
        for path in WORKFLOWS:
            for name, kwargs in cases.items():
                with self.subTest(path=path, case=name):
                    self.assertNotEqual(self.route(path, **kwargs), POOL)

    def test_external_fork_selects_hosted_prewarm_without_privilege(self):
        caller_file = ROOT / ".github/workflows/services-ci-pr.yml"
        callee_path = ".github/workflows/_service-ci-pr.yml"
        caller = yaml.load(caller_file.read_text(), Loader=yaml.BaseLoader)
        callee_text = (ROOT / callee_path).read_text()
        callee = yaml.load(callee_text, Loader=yaml.BaseLoader)
        build = callee["jobs"]["build"]
        prewarm = next(step for step in build["steps"] if step.get("name") == "Pre-warm pinned public images for hosted PR builds")
        self.assertEqual(prewarm["run"], 'bash -e "$SERVICE_CI_HELPERS/prewarm-public-images.sh"')
        self.assertEqual(prewarm["env"], {"SERVICE": "${{ inputs.service }}"})
        self.assertEqual(set(caller["on"]), {"pull_request"})
        self.assertEqual(build["permissions"], {"contents": "read", "actions": "read"})
        self.assertEqual(set(callee["on"]["workflow_call"]["secrets"]), {"PACT_BROKER_PASSWORD"})
        expressions = re.findall(r"\$\{\{\s*(.*?)\s*\}\}", callee_text, re.DOTALL)
        self.assertEqual([value for value in expressions if re.search(r"\bsecrets\b", value)],
                         ["secrets.GRADLE_CACHE_WRITE_PASSWORD"])

        services = ("openbank-statement-service", "openbank-lending-service",
                    "openbank-customer-edge", "openbank-kyb-service",
                    "openbank-account-service")
        for service in services:
            with self.subTest(service=service):
                caller_job = caller["jobs"]["build_pr_" + service.replace("-", "_")]
                self.assertEqual(caller_job["uses"], "./" + callee_path)
                self.assertEqual(caller_job["with"], {"service": service})
                ctx = context(service, {"PR_RUNNER_POOL": POOL, "PR_RUNNER_SERVICES": json.dumps(services)},
                              head_repo="fixture-owner/fixture-fork")
                ctx.update({
                    "runner": {"environment": "github-hosted"},
                    "needs": {
                        "changes": {"result": "success", "outputs": {"any": "true", "services": json.dumps([service])}},
                        "publication-ready": {"result": "skipped"},
                    },
                    "test": {"cancelled": False},
                    "secrets": {"PACT_BROKER_PASSWORD": "fake-secret-control"},
                })

                def evaluate(expression, context=ctx):
                    expression = expression.strip()
                    if expression.startswith("${{") and expression.endswith("}}"):
                        expression = expression[3:-2]
                    return Expr(expression.replace("cancelled()", "test.cancelled"), context).evaluate()

                def resolve(value):
                    return evaluate(value) if value.strip().startswith("${{") else value

                self.assertTrue(evaluate(caller_job["if"]))
                self.assertEqual(evaluate(runs_on(callee_path)), "ubuntu-latest")
                self.assertTrue(evaluate(prewarm["if"]))
                self.assertEqual(resolve(build.get("environment", "")), "")
                self.assertEqual(set(caller_job["secrets"]), {"PACT_BROKER_PASSWORD"})
                self.assertEqual(resolve(caller_job["secrets"]["PACT_BROKER_PASSWORD"]), "")

                ctx["needs"]["changes"]["outputs"]["services"] = "[]"
                self.assertFalse(evaluate(caller_job["if"]))
                ctx["needs"]["changes"]["outputs"]["services"] = json.dumps([service])
                ctx["needs"]["publication-ready"]["result"] = "failure"
                self.assertFalse(evaluate(caller_job["if"]))
                ctx["needs"]["publication-ready"]["result"] = "skipped"
                ctx["test"]["cancelled"] = True
                self.assertFalse(evaluate(caller_job["if"]))
                ctx["runner"]["environment"] = "self-hosted"
                self.assertFalse(evaluate(prewarm["if"]))

    def test_fork_cache_step_refuses_write_even_with_an_injected_fixture_value(self):
        helper = ROOT / ".github/scripts/service-ci-steps/remote-build-cache.sh"

        def run(event, ref):
            with tempfile.TemporaryDirectory() as tmp:
                env_file = Path(tmp) / "github-env"
                subprocess.run(
                    ["bash", "-e", str(helper)],
                    env={"GITHUB_ENV": str(env_file), "GITHUB_EVENT_NAME": event,
                         "GITHUB_REF": ref, "W": "fake-write-control"},
                    capture_output=True, text=True, check=True,
                )
                return dict(line.split("=", 1) for line in env_file.read_text().splitlines())

        # Positive control: the same fixture value does grant a write from main's own push.
        self.assertEqual(run("push", "refs/heads/main")["GRADLE_REMOTE_CACHE_PUSH"], "true")
        # The pull_request ref with main's ref isolates the event guard from the ref guard.
        for ref in ("refs/pull/42/merge", "refs/heads/main"):
            with self.subTest(ref=ref):
                state = run("pull_request", ref)
                self.assertEqual(state["GRADLE_REMOTE_CACHE_PUSH"], "false")
                self.assertEqual(state["GRADLE_REMOTE_CACHE_USER"], "ci-read")
                self.assertEqual(state["GRADLE_REMOTE_CACHE_PASSWORD"], "")

    def test_unrelated_routes_unchanged(self):
        for path in WORKFLOWS:
            mini = {"MINI_RUNNER_SERVICES": json.dumps([LEDGER])}
            self.assertEqual(
                self.route(path, service=LEDGER, variables=mini, event="schedule", ref="refs/heads/main"),
                "openbank-mini",
            )
            self.assertEqual(self.route(path, service=LEDGER, variables={}), "ubuntu-latest")


if __name__ == "__main__":
    unittest.main()
