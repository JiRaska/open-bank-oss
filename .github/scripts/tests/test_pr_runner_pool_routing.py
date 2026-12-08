"""Evaluate the real build `runs-on` expression: only allowlisted services' same-repo PRs reach the PR pool."""
# SPDX-License-Identifier: Apache-2.0
import json
import re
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
