# SPDX-License-Identifier: Apache-2.0
"""Exercise the actual workflow commands with harmless synthetic provider output."""
import json
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
CANARY = "SYNTHETIC_PRIVATE_PROVIDER_OUTPUT_7c5a"


class WorkflowOutputTest(unittest.TestCase):
    def step_run(self, job, step_name):
        # Extract only the explicitly indented workflow run blocks used here.
        # Fail closed on missing/ambiguous structure; no YAML dependency is needed
        # before the workflow's credential setup.
        source = (ROOT / ".github/workflows/platform-tofu.yml").read_text()
        jobs = re.findall(rf"^  {re.escape(job)}:\n(.*?)(?=^  [\w-]+:|\Z)",
                          source, re.MULTILINE | re.DOTALL)
        self.assertEqual(len(jobs), 1)
        steps = re.findall(rf"^      - name: {re.escape(step_name)}\n(.*?)(?=^      - |\Z)",
                           jobs[0], re.MULTILINE | re.DOTALL)
        self.assertEqual(len(steps), 1)
        run = re.search(r"^        run: (.*)$", steps[0], re.MULTILINE)
        self.assertIsNotNone(run)
        if run.group(1) != "|":
            return run.group(1)
        lines = steps[0][run.end():].splitlines()
        return "\n".join(line[10:] for line in lines if line.startswith("          "))

    def invoke(self, job, step_name, code, scope="platform", invalid_plan=False,
               event_name="pull_request", details=False):
        run = self.step_run(job, step_name)
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            tofu = base / "tofu"
            tofu.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > args\nprintf "%s\\n" "$FAKE_STDOUT"\nprintf "%s\\n" "$CANARY" >&2\n'
                            'case "$*" in *-out=tfplan*) printf synthetic > tfplan;; esac\nexit "$FAKE_EXIT"\n')
            tofu.chmod(0o700)
            summary = base / "summary"
            events = [{"type": "version", "ui": "1.2"},
                      {"type": "change_summary", "changes":
                       {"operation": "plan", "add": 0, "change": 0, "remove": 0}}]
            if scope == "mobsf-ecr-create":
                events[-1]["changes"]["add"] = 2
                for kind in ("repository", "lifecycle_policy"):
                    addr = f'aws_ecr_{kind}.service["openbank-mobsf"]'
                    events.insert(1, {"type": "planned_change", "@message": CANARY,
                                      "change": {"action": "create", "resource": {"addr": addr}}})
            output = CANARY if scope == "platform" or invalid_plan else "\n".join(map(json.dumps, events))
            if step_name == "tofu plan (read-only, no lock)":
                events = [
                    {"type": "planned_change", "@message": CANARY,
                     "change": {"action": "update",
                                "resource": {"resource": "aws_instance.preview",
                                             "resource_type": "aws_instance",
                                             "resource_name": "preview"}},
                     "values": {"secret": CANARY}},
                    {"type": "change_summary", "changes":
                     {"operation": "plan", "add": 0, "change": 1, "remove": 0}},
                ]
                output = "\n".join(map(json.dumps, events))
            env = dict(os.environ, PATH=f"{base}:{os.environ['PATH']}", FAKE_STDOUT=output,
                       CANARY=CANARY, FAKE_EXIT=str(code), RUNNER_TEMP=tmp,
                       GITHUB_WORKSPACE=str(ROOT), GITHUB_STEP_SUMMARY=str(summary),
                       GITHUB_OUTPUT=str(base / "github-output"),
                       ENV_DIR="synthetic", PLAN_SCOPE=scope, EVENT_NAME=event_name)
            if scope in {"admin-ui-evidence", "runtime-findings", "mobsf-ecr-create"} and step_name == "tofu apply (saved plan)":
                (base / "tfplan").write_text("synthetic")
                import hashlib
                digest = hashlib.sha256(b"synthetic").hexdigest()
                (base / "tfplan.sha256").write_text(digest + "  tfplan\n")
            result = subprocess.run(["bash", "-eo", "pipefail", "-c", run],
                                    cwd=base, env=env, capture_output=True, text=True, timeout=30, check=False)
            public = result.stdout + result.stderr + (summary.read_text() if summary.exists() else "")
            self.assertNotIn(CANARY, public)
            for log in base.glob("private-platform-*.log"):
                self.assertEqual(log.stat().st_mode & 0o777, 0o600)
            if scope == "mobsf-ecr-create" and step_name != "tofu apply (saved plan)" and not invalid_plan:
                expected = {f'-target=aws_ecr_{kind}.service["openbank-mobsf"]'
                            for kind in ("repository", "lifecycle_policy")}
                args = (base / "args").read_text().splitlines()
                self.assertEqual({arg for arg in args if arg.startswith("-target=")}, expected)
                self.assertEqual("-out=tfplan" in args, job == "apply")
            if details:
                artifact = base / "platform-tofu-drift-result.txt"
                return (result.returncode,
                        artifact.read_text() if artifact.exists() else "",
                        (base / "github-output").read_text()
                        if (base / "github-output").exists() else "")
            return result.returncode

    def test_init_output_is_private_even_on_failure(self):
        for job in ("plan", "apply"):
            for code in (0, 1):
                with self.subTest(job=job, code=code):
                    self.assertEqual(self.invoke(job, "tofu init", code), code)

    def test_preview_preserves_detailed_exit_semantics(self):
        for event_name in ("pull_request", "push"):
            for code in (0, 1, 2, 127):
                with self.subTest(event_name=event_name, code=code):
                    # A non-empty preview succeeds; genuine command failures stay red.
                    self.assertEqual(
                        self.invoke("plan", "tofu plan (read-only, no lock)", code,
                                    event_name=event_name),
                        0 if code == 2 else code,
                    )

    def test_preview_exit2_succeeds_and_uploads_sanitized_artifact(self):
        for event_name in ("pull_request", "push"):
            with self.subTest(event_name=event_name):
                rc, artifact, output = self.invoke(
                    "plan", "tofu plan (read-only, no lock)", 2,
                    event_name=event_name, details=True,
                )
                self.assertEqual(rc, 0)
                self.assertIn("aws_instance.preview: update", artifact)
                self.assertIn("Plan: 0 to add, 1 to change, 0 to destroy.", artifact)
                self.assertNotIn(CANARY, artifact)
                self.assertIn("exitcode=2\n", output)
        workflow = yaml.safe_load((ROOT / ".github/workflows/platform-tofu.yml").read_text())
        steps = workflow["jobs"]["plan"]["steps"]
        upload = next(step for step in steps
                      if step.get("name") == "Upload sanitized drift result")
        self.assertIn("always()", upload["if"])
        self.assertIn("steps.drift.outputs.exitcode", upload["if"])
        self.assertEqual(upload["with"]["path"],
                         "${{ runner.temp }}/platform-tofu-drift-result.txt")

    def test_saved_plan_output_is_private(self):
        for code in (0, 1):
            with self.subTest(code=code):
                self.assertEqual(self.invoke("apply", "tofu plan -out", code), code)

    def test_apply_output_is_private(self):
        for code in (0, 1):
            with self.subTest(code=code):
                self.assertEqual(self.invoke("apply", "tofu apply (saved plan)", code), code)

    def test_targeted_evidence_plan_remains_guarded_and_private(self):
        self.assertEqual(self.invoke("apply", "tofu plan -out", 0, "admin-ui-evidence"), 0)
        self.assertNotEqual(self.invoke("apply", "tofu plan -out", 0,
                                       "admin-ui-evidence", invalid_plan=True), 0)
        self.assertEqual(self.invoke("apply", "tofu plan -out", 1, "admin-ui-evidence"), 1)

    def test_targeted_apply_keeps_digest_check(self):
        self.assertEqual(self.invoke("apply", "tofu apply (saved plan)", 0,
                                     "admin-ui-evidence"), 0)

    def test_mobsf_preview_and_saved_plan_require_both_targets(self):
        for job, step in [("plan", "Preview the MobSF ECR repository and lifecycle policy (read-only)"),
                          ("apply", "tofu plan -out")]:
            with self.subTest(job=job):
                self.assertEqual(self.invoke(job, step, 0, "mobsf-ecr-create"), 0)
                self.assertNotEqual(self.invoke(job, step, 0, "mobsf-ecr-create", invalid_plan=True), 0)
                self.assertNotEqual(self.invoke(job, step, 1, "mobsf-ecr-create"), 0)
        self.assertEqual(self.invoke("apply", "tofu apply (saved plan)", 0, "mobsf-ecr-create"), 0)

    def test_runtime_findings_targeted_plan_and_apply_are_guarded_and_private(self):
        self.assertEqual(self.invoke("apply", "tofu plan -out", 0, "runtime-findings"), 0)
        self.assertNotEqual(self.invoke("apply", "tofu plan -out", 0, "runtime-findings", invalid_plan=True), 0)
        self.assertEqual(self.invoke("apply", "tofu apply (saved plan)", 0, "runtime-findings"), 0)

    def test_missing_masked_configuration_fails_closed(self):
        for job in ("plan", "apply"):
            for role, region in (("", ""), ("", "synthetic-region"), ("synthetic-role", ""),
                                 ("synthetic-role", "synthetic-region")):
                with self.subTest(job=job, role=bool(role), region=bool(region)):
                    result = subprocess.run(
                        ["bash", "-e", "-c", self.step_run(job, "Require masked platform configuration")],
                        env=dict(os.environ, PLATFORM_ROLE=role, AWS_REGION=region),
                        capture_output=True, text=True, timeout=30, check=False)
                    self.assertEqual(result.returncode, 1)
                    self.assertNotIn("synthetic-role", result.stdout + result.stderr)

    def test_workflow_has_no_literal_cloud_roles_and_masks_account(self):
        source = (ROOT / ".github/workflows/platform-tofu.yml").read_text()
        # A format validator contains an ARN prefix, but must contain no concrete
        # account/role identity. Distinguish syntax from an embedded role value.
        self.assertNotRegex(source, r"arn:aws:iam::[0-9]{12}:role/")
        self.assertEqual(source.count("mask-aws-account-id: true"), 2)
        self.assertIn("PLATFORM_ROLE: ${{ secrets.PLATFORM_TOFU_PLAN_ROLE }}", source)
        self.assertIn("PLATFORM_ROLE: ${{ secrets.PLATFORM_TOFU_APPLY_ROLE }}", source)

    def test_account_is_registered_for_masking_before_credentials(self):
        for job in ("plan", "apply"):
            result = subprocess.run(
                ["bash", "-e", "-c", self.step_run(job, "Require masked platform configuration")],
                env=dict(os.environ, PLATFORM_ROLE="arn:aws:iam::000000000000:role/synthetic-plan",
                         AWS_REGION="synthetic-region"),
                capture_output=True, text=True, timeout=30, check=False)
            self.assertEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "::add-mask::000000000000\n")
            self.assertEqual(result.stderr, "")


if __name__ == "__main__":
    unittest.main()
