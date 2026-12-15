# SPDX-License-Identifier: Apache-2.0
"""Exercise scheduled OpenTofu drift detection with synthetic provider output."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / ".github/scripts/private-platform-drift-plan.py"
WORKFLOW = ROOT / ".github/workflows/platform-tofu-drift.yml"
CANARY = "SYNTHETIC_PRIVATE_PROVIDER_OUTPUT_7c5a"


class DriftPlanTest(unittest.TestCase):
    def invoke(self, code):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            tofu = base / "tofu"
            tofu.write_text(
                '#!/bin/sh\nprintf "%s\\n" "$CANARY"\nprintf "%s\\n" "$CANARY" >&2\n'
                'exit "$FAKE_EXIT"\n'
            )
            tofu.chmod(0o700)
            output = base / "github-output"
            summary = base / "summary"
            env = dict(
                os.environ,
                PATH=f"{base}:{os.environ['PATH']}",
                CANARY=CANARY,
                FAKE_EXIT=str(code),
                RUNNER_TEMP=tmp,
                GITHUB_OUTPUT=str(output),
                GITHUB_STEP_SUMMARY=str(summary),
            )
            result = subprocess.run(
                ["python3", str(SCRIPT)], env=env, capture_output=True, text=True,
                timeout=30, check=False,
            )
            public = result.stdout + result.stderr
            public += summary.read_text() if summary.exists() else ""
            artifact = base / "platform-tofu-drift-result.txt"
            artifact_text = artifact.read_text() if artifact.exists() else ""
            self.assertNotIn(CANARY, public)
            self.assertNotIn(CANARY, artifact_text)
            for log in base.glob("private-platform-drift-*.log"):
                self.assertEqual(log.stat().st_mode & 0o777, 0o600)
            recorded = output.read_text() if output.exists() else ""
            return result.returncode, artifact_text, recorded

    def test_empty_plan_is_not_drift(self):
        rc, artifact, output = self.invoke(0)
        self.assertEqual(rc, 0)
        self.assertEqual(artifact, "Platform drift: no changes. Detailed output is private.\n")
        self.assertIn("drift=false\n", output)
        self.assertIn("exitcode=0\n", output)

    def test_nonempty_plan_is_a_recorded_signal_not_a_job_error(self):
        rc, artifact, output = self.invoke(2)
        self.assertEqual(rc, 0)
        self.assertEqual(artifact, "Platform drift: changes pending. Detailed output is private.\n")
        self.assertIn("drift=true\n", output)
        self.assertIn("exitcode=2\n", output)

    def test_plan_errors_remain_failures(self):
        for code in (1, 127):
            with self.subTest(code=code):
                rc, _, output = self.invoke(code)
                self.assertEqual(rc, code)
                self.assertIn("drift=false\n", output)
                self.assertIn(f"exitcode={code}\n", output)

    def test_schedule_is_separate_from_preview_and_cannot_apply(self):
        workflow = yaml.safe_load(WORKFLOW.read_text())
        self.assertNotIn("pull_request", workflow[True])
        self.assertNotIn("push", workflow[True])
        self.assertEqual(set(workflow[True]), {"schedule"})
        self.assertEqual(set(workflow["jobs"]), {"plan", "record-drift"})
        plan = workflow["jobs"]["plan"]
        self.assertEqual(plan["permissions"], {"contents": "read", "id-token": "write"})
        self.assertNotIn("issues", plan["permissions"])
        source = WORKFLOW.read_text()
        self.assertNotIn("tofu apply", source)
        self.assertIn("private-platform-drift-plan.py", source)
        record = workflow["jobs"]["record-drift"]
        self.assertEqual(record["permissions"], {"contents": "read", "issues": "write"})
        self.assertNotIn("id-token", record["permissions"])


if __name__ == "__main__":
    unittest.main()
