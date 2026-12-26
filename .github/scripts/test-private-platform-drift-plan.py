# SPDX-License-Identifier: Apache-2.0
"""Exercise scheduled OpenTofu drift detection with synthetic provider output."""
import base64
import json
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
    def invoke(self, code, events=None):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            tofu = base / "tofu"
            tofu.write_text(
                '#!/bin/sh\nprintf "%s\\n" "$FAKE_EVENTS"\nprintf "%s\\n" "$CANARY" >&2\n'
                'exit "$FAKE_EXIT"\n'
            )
            tofu.chmod(0o700)
            if events is None:
                if code == 2:
                    events = [
                        {"type": "planned_change",
                         "change": {"action": "create", "@message": CANARY,
                                    "resource": {
                                        "addr": f'aws_s3_bucket.logs["{CANARY}"]',
                                        "resource": f'aws_s3_bucket.logs["prefix]{CANARY}"]',
                                        "resource_addr": f'aws_s3_bucket.logs["{CANARY}"]',
                                        "resource_type": "aws_s3_bucket",
                                        "resource_name": "logs",
                                    }},
                         "@message": CANARY,
                         "values": {"secret": CANARY}},
                        {"type": "planned_change",
                         "change": {"action": "update",
                                    "resource": {"addr": "aws_instance.api",
                                                 "resource_type": "aws_instance",
                                                 "resource_name": "api"}}},
                        {"type": "change_summary",
                         "changes": {"operation": "plan", "add": 1, "change": 1, "remove": 0}},
                    ]
                else:
                    events = [{"type": "change_summary",
                               "changes": {"operation": "plan", "add": 0, "change": 0, "remove": 0}}]
            raw_events = "\n".join(json.dumps(event) for event in events)
            output = base / "github-output"
            summary = base / "summary"
            env = dict(
                os.environ,
                PATH=f"{base}:{os.environ['PATH']}", CANARY=CANARY,
                FAKE_EVENTS=raw_events, FAKE_EXIT=str(code), RUNNER_TEMP=tmp,
                GITHUB_OUTPUT=str(output), GITHUB_STEP_SUMMARY=str(summary),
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
        self.assertIn("no changes", artifact)
        self.assertIn("Plan: 0 to add, 0 to change, 0 to destroy.", artifact)
        self.assertIn("drift=false\n", output)
        self.assertIn("exitcode=0\n", output)

    def test_nonempty_plan_records_actual_resource_actions_without_values(self):
        rc, artifact, output = self.invoke(2)
        self.assertEqual(rc, 0)
        self.assertIn("aws_s3_bucket.logs: create", artifact)
        self.assertIn("aws_instance.api: update", artifact)
        self.assertIn("Plan: 1 to add, 1 to change, 0 to destroy.", artifact)
        self.assertNotIn("@message", artifact)
        self.assertNotIn("values", artifact)
        self.assertIn("drift=true\n", output)
        self.assertIn("exitcode=2\n", output)
        self.assertIn("diff_b64=", output)
        encoded = next(line.split("=", 1)[1] for line in output.splitlines()
                       if line.startswith("diff_b64="))
        decoded = base64.b64decode(encoded).decode("utf-8")
        self.assertEqual(decoded, artifact)
        self.assertIn("aws_s3_bucket.logs: create", decoded)
        self.assertIn("aws_instance.api: update", decoded)
        self.assertNotIn(CANARY, decoded)

    def test_removal_from_state_is_published_as_forget(self):
        rc, artifact, output = self.invoke(2, events=[
            {"type": "planned_change",
             "change": {"action": "remove", "reason": CANARY,
                        "resource": {"resource_type": "kubectl_manifest",
                                     "resource_name": "seed"}}},
            {"type": "change_summary",
             "changes": {"operation": "plan", "add": 0, "change": 0, "remove": 0, "forget": 1}},
        ])
        self.assertEqual(rc, 0)
        self.assertIn("kubectl_manifest.seed: forget", artifact)
        self.assertIn("Plan: 0 to add, 0 to change, 0 to destroy.", artifact)
        self.assertIn("drift=true\n", output)

    def test_instance_addresses_without_static_identity_fail_closed(self):
        events = [
            {"type": "planned_change",
             "change": {"action": "create",
                        "resource": {
                            "addr": f'aws_s3_bucket.logs["{CANARY}"]',
                            "resource": f'aws_s3_bucket.logs["prefix]{CANARY}"]',
                            "resource_addr": f'aws_s3_bucket.logs["{CANARY}"]',
                        }}},
            {"type": "change_summary",
             "changes": {"operation": "plan", "add": 1, "change": 0, "remove": 0}},
        ]
        rc, artifact, output = self.invoke(2, events=events)
        self.assertEqual(rc, 73)
        self.assertIn("drift=false\n", output)
        self.assertIn("exitcode=2\n", output)
        self.assertNotIn(CANARY, artifact)
        self.assertNotIn("diff_b64=", output)

    def test_non_string_actions_fail_closed(self):
        for action in (["create", CANARY], {"value": CANARY}):
            with self.subTest(action=action):
                events = [
                    {"type": "planned_change",
                     "change": {"action": action,
                                "resource": {"resource_type": "aws_s3_bucket",
                                             "resource_name": "logs"}}},
                    {"type": "change_summary",
                     "changes": {"operation": "plan", "add": 1, "change": 0, "remove": 0}},
                ]
                rc, artifact, output = self.invoke(2, events=events)
                self.assertEqual(rc, 73)
                self.assertEqual(
                    artifact,
                    "Platform drift: plan sanitization failed; raw output remains private.\n",
                )
                self.assertEqual(output, "exitcode=2\ndrift=false\n")
                self.assertNotIn(CANARY, artifact)
                self.assertNotIn("diff_b64=", output)

    def test_plan_errors_remain_failures(self):
        for code in (1, 127):
            with self.subTest(code=code):
                rc, _, output = self.invoke(code)
                self.assertEqual(rc, code)
                self.assertIn("drift=false\n", output)
                self.assertIn(f"exitcode={code}\n", output)

    def test_nonempty_plan_without_machine_readable_changes_fails_closed(self):
        rc, artifact, output = self.invoke(2, events=[{"type": "diagnostic", "detail": CANARY}])
        self.assertNotEqual(rc, 0)
        self.assertIn("drift=false\n", output)
        self.assertNotIn(CANARY, artifact)

    def test_issue_body_contains_the_same_sanitized_diff(self):
        rc, artifact, output = self.invoke(2)
        self.assertEqual(rc, 0)
        encoded = next(line.split("=", 1)[1] for line in output.splitlines()
                       if line.startswith("diff_b64="))
        workflow = yaml.safe_load(WORKFLOW.read_text())
        record = workflow["jobs"]["record-drift"]
        step = record["steps"][0]
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            capture = base / "issue-body"
            gh = base / "gh"
            gh.write_text(
                '#!/bin/sh\n'
                'if [ "$1 $2" = "issue list" ]; then exit 0; fi\n'
                'if [ "$1 $2" = "issue create" ]; then\n'
                '  while [ "$#" -gt 0 ]; do\n'
                '    if [ "$1" = "--body-file" ]; then cp "$2" "$CAPTURE"; exit 0; fi\n'
                '    shift\n'
                '  done\n'
                'fi\nexit 1\n'
            )
            gh.chmod(0o700)
            env = dict(
                os.environ, PATH=f"{base}:{os.environ['PATH']}", CAPTURE=str(capture),
                RUNNER_TEMP=tmp, GH_TOKEN="synthetic", GH_REPO="example/repo",
                GITHUB_SERVER_URL="https://github.example", GITHUB_REPOSITORY="example/repo",
                GITHUB_RUN_ID="123", SANITIZED_DIFF_B64=encoded,
            )
            result = subprocess.run(
                ["bash", "-euo", "pipefail", "-c", step["run"]], env=env,
                capture_output=True, text=True, timeout=30, check=False,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            body = capture.read_text()
            self.assertIn(artifact, body)
            self.assertEqual(base64.b64decode(encoded).decode("utf-8"), artifact)
            self.assertIn("aws_s3_bucket.logs: create", body)
            self.assertNotIn(CANARY, body)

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
