"""Evaluate merge-train.yml's real `build` runs-on: only the allowlisted credential-less pool replaces ubuntu-latest (#17960)."""
# SPDX-License-Identifier: Apache-2.0
import sys
import unittest
from pathlib import Path

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_pr_runner_pool_routing import Expr  # noqa: E402  (shared minimal expression evaluator)

ROOT = Path(__file__).resolve().parents[3]
WORKFLOW = ROOT / ".github/workflows/merge-train.yml"
POOL = "openbank-pr"
HOSTED = "ubuntu-latest"


def jobs():
    return yaml.safe_load(WORKFLOW.read_text())["jobs"]


def runs_on_expr(job="build"):
    raw = str(jobs()[job]["runs-on"]).strip()
    assert raw.startswith("${{") and raw.endswith("}}"), raw
    return raw[3:-2]


def route(variables, event="schedule", ref="refs/heads/main"):
    ctx = {"vars": variables, "github": {"event_name": event, "ref": ref}}
    return Expr(runs_on_expr(), ctx).evaluate()


class MergeTrainBuildRunnerTest(unittest.TestCase):
    def test_build_is_still_the_no_secrets_job(self):
        self.assertEqual(jobs()["build"]["name"], "build one train (no secrets)")

    def test_unset_variable_builds_hosted(self):
        self.assertEqual(route({}), HOSTED)
        self.assertEqual(route({"MERGE_TRAIN_BUILD_RUNNER": ""}), HOSTED)

    def test_non_allowlisted_value_builds_hosted(self):
        # The privileged labels above all: the train-key host and the in-cluster pool.
        for value in ("openbank-mini", "openbank-build", "self-hosted", "openbank-pr-x", "OPENBANK-PR ",
                      '["openbank-pr"]', "ubuntu-24.04-arm"):
            with self.subTest(value=value):
                self.assertEqual(route({"MERGE_TRAIN_BUILD_RUNNER": value}), HOSTED)

    def test_allowlisted_value_routes_to_pool(self):
        for event in ("schedule", "push", "workflow_run", "pull_request_target", "workflow_dispatch"):
            with self.subTest(event=event):
                self.assertEqual(route({"MERGE_TRAIN_BUILD_RUNNER": POOL}, event=event), POOL)

    def test_other_runner_variables_never_route_build(self):
        # MERGE_TRAIN_RUNNER moves settle/publish (App keys); it must have no say over build.
        both = {"MERGE_TRAIN_RUNNER": "openbank-mini", "PR_RUNNER_POOL": POOL}
        self.assertEqual(route(both), HOSTED)
        self.assertNotIn("MERGE_TRAIN_RUNNER", runs_on_expr())
        self.assertEqual(route({**both, "MERGE_TRAIN_BUILD_RUNNER": POOL}), POOL)

    def test_allowlist_is_exactly_the_pool(self):
        self.assertIn("""fromJSON('["openbank-pr"]')""", runs_on_expr())


if __name__ == "__main__":
    unittest.main()
