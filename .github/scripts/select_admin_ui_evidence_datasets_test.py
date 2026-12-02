from __future__ import annotations

import unittest
from pathlib import Path

from select_admin_ui_evidence_datasets import ALL_DATASETS, WORKFLOW_PATHS, select_datasets, select_source

REPO_ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = REPO_ROOT / ".github/workflows/admin-ui-evidence.yml"


class DatasetSelectionTests(unittest.TestCase):
    def test_completed_workflows_select_only_their_datasets(self):
        self.assertEqual(select_datasets("workflow_run", "CI"), [
            "gate-health", "readiness", "test-intelligence", "content",
        ])
        self.assertEqual(select_datasets("workflow_run", "Services CI"), ["test-intelligence"])
        self.assertEqual(select_datasets("workflow_run", "Security KPI snapshot"), ["security-kpis"])
        with self.assertRaisesRegex(ValueError, "unsupported evidence producer"):
            select_datasets("workflow_run", "Pact drift check")

    def test_failed_performance_attempt_refreshes_current_catalogue_only(self):
        for name in ("Performance gate", "Perf baseline"):
            for conclusion in ("success", "failure", "cancelled", "timed_out", "skipped"):
                with self.subTest(name=name, conclusion=conclusion):
                    self.assertEqual(select_datasets("workflow_run", name), ["test-intelligence"])
                    self.assertEqual(select_source("workflow_run", event_sha="a" * 40,
                        repository="owner/repo", workflow_name=name, workflow_path=WORKFLOW_PATHS[name],
                        workflow_sha="b" * 40, workflow_repository="owner/repo", workflow_branch="main",
                        workflow_status="completed", workflow_conclusion=conclusion), "a" * 40)

    def test_source_authorization_rejects_forks_paths_branches_and_unfinished_runs(self):
        base = dict(event_sha="a" * 40, repository="owner/repo", workflow_name="Performance gate",
                    workflow_path=WORKFLOW_PATHS["Performance gate"], workflow_sha="b" * 40,
                    workflow_repository="owner/repo", workflow_branch="main",
                    workflow_status="completed", workflow_conclusion="failure")
        for change in ({"workflow_repository": "fork/repo"}, {"workflow_branch": "feature"},
                       {"workflow_path": ".github/workflows/other.yml"}, {"workflow_sha": "b" * 7},
                       {"workflow_status": "in_progress"}, {"workflow_conclusion": ""},
                       {"event_sha": "not-a-sha"}, {"workflow_name": "untrusted"}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                select_source("workflow_run", **(base | change))

    def test_nonperformance_producers_still_require_success_and_keep_source_identity(self):
        for name in ("CI", "Services CI", "Security KPI snapshot"):
            base = dict(event_sha="a" * 40, repository="owner/repo", workflow_name=name,
                        workflow_path=WORKFLOW_PATHS[name], workflow_sha="b" * 40,
                        workflow_repository="owner/repo", workflow_branch="main", workflow_status="completed")
            with self.assertRaises(ValueError):
                select_source("workflow_run", **base, workflow_conclusion="failure")
            self.assertEqual(select_source("workflow_run", **base, workflow_conclusion="success"),
                             "a" * 40 if name == "Security KPI snapshot" else "b" * 40)

    def test_schedule_and_manual_selection_keep_existing_scope(self):
        self.assertEqual(select_datasets("schedule"), ALL_DATASETS)
        self.assertEqual(select_datasets("workflow_dispatch"), ALL_DATASETS)
        for dataset in ALL_DATASETS:
            with self.subTest(dataset=dataset):
                self.assertEqual(select_datasets("workflow_dispatch", dataset=dataset), [dataset])
        with self.assertRaisesRegex(ValueError, "unsupported evidence dataset"):
            select_datasets("workflow_dispatch", dataset="unknown")

    def test_workflow_matrix_consumes_the_tested_selector(self):
        source = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn('workflows: ["CI", "Services CI", "Security KPI snapshot", "Performance gate", "Perf baseline"]', source)
        self.assertNotIn('"Pact drift check"', source)
        self.assertIn("python3 .github/scripts/select_admin_ui_evidence_datasets.py", source)
        self.assertIn("dataset: ${{ fromJSON(needs.authorize-source.outputs.datasets) }}", source)
        self.assertIn('if [ -n "$ROLLBACK_SNAPSHOT" ] && [ "$SELECTED_DATASET" = all ]; then', source)

    def test_test_intelligence_contracts_carry_broker_verdicts(self):
        # Without quality-report.json every published contract row was `unknown` with no
        # reason (132/132) while the Broker held 102 passed + 30 pending-verification.
        source = WORKFLOW.read_text(encoding="utf-8")
        branch = source.split("test-intelligence)", 1)[1].split(";;", 1)[0]
        quality = branch.index("scripts/collect-quality-report.mjs")
        self.assertLess(quality, branch.index("collect-admin-ui-test-evidence.py"))
        for name in ("PACT_BROKER_URL", "PACT_BROKER_USERNAME", "PACT_BROKER_PASSWORD"):
            self.assertIn(f"{name}: ${{{{ matrix.dataset == 'test-intelligence' && ", source)
        # Pact provenance is git history; a depth-1 clone stamps HEAD on every Pact.
        self.assertIn("fetch-depth: ${{ matrix.dataset == 'test-intelligence' && '0' || '1' }}", source)


class FailedProducerSkipTest(unittest.TestCase):
    """A failed non-performance producer skips authorize-source instead of failing it."""

    @staticmethod
    def _authorize_if() -> str:
        import yaml

        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        return " ".join(workflow["jobs"]["authorize-source"]["if"].split())

    @staticmethod
    def _evaluate(condition: str, event: str, name: str, conclusion: str) -> bool:
        """Evaluate the job condition with a tiny GitHub-expression subset."""
        import re

        values = {
            "github.ref": "refs/heads/main",
            "github.event_name": event,
            "github.event.workflow_run.conclusion": conclusion,
            "github.event.workflow_run.name": name,
        }
        expr = condition
        for key, value in values.items():
            expr = expr.replace(key, repr(value))
        expr = expr.replace("&&", " and ").replace("||", " or ")
        if re.search(r"[A-Za-z_]+\.[A-Za-z_]", expr.replace("'", "").replace("refs/heads/main", "")):
            raise AssertionError(f"unevaluated context left in {expr!r}")
        return bool(eval(expr, {"__builtins__": {}}))

    def test_failed_nonperformance_producer_skips_and_others_run(self):
        condition = self._authorize_if()
        for name in ("CI", "Services CI", "Security KPI snapshot"):
            with self.subTest(name=name):
                self.assertTrue(self._evaluate(condition, "workflow_run", name, "success"))
                for conclusion in ("failure", "cancelled", "timed_out"):
                    self.assertFalse(self._evaluate(condition, "workflow_run", name, conclusion))
        for name in ("Performance gate", "Perf baseline"):
            for conclusion in ("success", "failure", "cancelled"):
                with self.subTest(name=name, conclusion=conclusion):
                    self.assertTrue(self._evaluate(condition, "workflow_run", name, conclusion))
        for event in ("schedule", "workflow_dispatch"):
            self.assertTrue(self._evaluate(condition, event, "", ""))

    def test_must_fail_a_condition_that_admits_failed_ci_is_caught(self):
        # Negative control: the pre-fix condition let a failed CI run reach the selector.
        self.assertTrue(self._evaluate("github.ref == 'refs/heads/main'", "workflow_run", "CI", "failure"))

    def test_skip_list_matches_the_selector_performance_workflows(self):
        from select_admin_ui_evidence_datasets import PERFORMANCE_WORKFLOWS

        condition = self._authorize_if()
        for name in PERFORMANCE_WORKFLOWS:
            self.assertIn(f"github.event.workflow_run.name == '{name}'", condition)


class SupersededSourceSkipTest(unittest.TestCase):
    """A workflow_run for a commit main has moved past must not start a collector."""

    def test_superseded_workflow_run_selects_no_dataset_and_skips_publish(self) -> None:
        import yaml

        workflow = yaml.safe_load((Path(__file__).resolve().parents[1] / "workflows" / "admin-ui-evidence.yml").read_text())
        jobs = workflow["jobs"]
        resolve = next(step["run"] for step in jobs["authorize-source"]["steps"] if step.get("id") == "source")
        check = resolve.index("git ls-remote --exit-code origin refs/heads/main")
        self.assertLess(resolve.index('if [ "$EVENT_NAME" = workflow_run ]'), check)
        self.assertLess(check, resolve.index("datasets='[]'"))
        self.assertLess(resolve.index("datasets='[]'"), resolve.index('echo "datasets=$datasets"'))
        # An empty matrix is a workflow error, so the publish job itself must be skipped.
        self.assertIn("needs.authorize-source.outputs.datasets != '[]'", jobs["publish"]["if"])

    def _run_guard(self, event: str, sha: str, main: str) -> str:
        """Execute the step's real superseded-source guard with `git` stubbed; return datasets."""
        import os
        import subprocess
        import tempfile
        import yaml

        workflow = yaml.safe_load((Path(__file__).resolve().parents[1] / "workflows" / "admin-ui-evidence.yml").read_text())
        run = next(step["run"] for step in workflow["jobs"]["authorize-source"]["steps"] if step.get("id") == "source")
        guard = run[run.index('if [ "$EVENT_NAME" = workflow_run ]'):]
        with tempfile.TemporaryDirectory() as tmp:
            stub = Path(tmp, "git")
            stub.write_text(f"#!/bin/sh\nprintf '%s\\trefs/heads/main\\n' {main}\n")
            stub.chmod(0o755)
            out = Path(tmp, "out")
            script = f"set -euo pipefail\nsha={sha}\ndatasets='[\"pact\"]'\n{guard}"
            env = {**os.environ, "PATH": f"{tmp}:{os.environ['PATH']}", "EVENT_NAME": event, "GITHUB_OUTPUT": str(out)}
            subprocess.run(["bash", "-c", script], check=True, env=env, capture_output=True, text=True)
            return dict(line.split("=", 1) for line in out.read_text().splitlines())["datasets"]

    def test_guard_skips_a_superseded_source_and_keeps_a_current_one(self) -> None:
        self.assertEqual("[]", self._run_guard("workflow_run", "a" * 40, "b" * 40))
        self.assertEqual('["pact"]', self._run_guard("workflow_run", "a" * 40, "a" * 40))
        self.assertEqual('["pact"]', self._run_guard("schedule", "a" * 40, "b" * 40))


if __name__ == "__main__":
    unittest.main()
