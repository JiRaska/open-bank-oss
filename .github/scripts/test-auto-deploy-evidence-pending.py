# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""An empty reconcile has two meanings, and the watch on the scheduled lane must see both.

"Everything is up to date" is a green run. "Services are behind main but none can be offered
yet" delivered nothing, so it must end red: detect-auto-deploy-stuck.py reads a green scheduled
run as recovery and its workflow closes the alarm.

This runs the real shell of the detect step and of the evidence-pending job, taken from
auto-deploy.yml, with only git, the hold parser and the lag probe replaced by stubs.
"""

from __future__ import annotations

import importlib.util
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

import yaml

SCRIPTS = Path(__file__).resolve().parent
WORKFLOW = yaml.safe_load((SCRIPTS.parent / "workflows" / "auto-deploy.yml").read_text())
CHANGES = WORKFLOW["jobs"]["changes"]
DETECT = next(step for step in CHANGES["steps"] if step.get("id") == "detect")
TOKEN = "fixture-token"

SPEC = importlib.util.spec_from_file_location("stuck", SCRIPTS / "detect-auto-deploy-stuck.py")
assert SPEC and SPEC.loader
STUCK = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(STUCK)

PROBE_STUB = """#!/usr/bin/env bash
printf '%s' "${GH_TOKEN:-}" > "$STUB_DIR/token"
[ "$STUB_PENDING" != true ] || echo "evidence_pending=true" >> "$RECONCILE_OUTPUT"
echo '[]'
"""


def step_env(name: str) -> str:
    """Resolve a detect-step env entry the way the runner would, for the one secret we stub."""
    value = str(DETECT["env"].get(name, ""))
    return TOKEN if value == "${{ github.token }}" else ""


def run_tick(pending: bool) -> tuple[dict[str, str], str, str]:
    """Return (detect outputs, token the probe saw, conclusion of the scheduled run)."""
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        bin_dir, scripts, venv = root / "bin", root / ".github/scripts", root / "deploy-hold-venv/bin"
        for folder in (bin_dir, scripts, venv):
            folder.mkdir(parents=True)
        stubs = {
            bin_dir / "git": "#!/bin/sh\nexit 0\n",
            venv / "python": "#!/bin/sh\nexit 0\n",
            scripts / "auto-deploy-reconcile-lag.sh": PROBE_STUB,
            # These three are fed through a pipe. A stub that exits without reading it can end the
            # writer with SIGPIPE, which `pipefail` turns into a failed step with no message.
            scripts / "libs-change-dependents.sh": "cat > /dev/null\n",
            scripts / "auto-deploy-template-dependents.sh": "cat > /dev/null\n",
            scripts / "runtime_resource_inputs.py": "import sys\nsys.stdin.read()\n",
        }
        for path, text in stubs.items():
            path.write_text(text)
            path.chmod(0o755)
        output, summary = root / "output", root / "summary"
        output.touch()
        env = {
            "PATH": f"{bin_dir}:{os.environ['PATH']}",
            "HOME": tmp,
            "RUNNER_TEMP": tmp,
            "STUB_DIR": tmp,
            "STUB_PENDING": str(pending).lower(),
            "GITHUB_OUTPUT": str(output),
            "GITHUB_STEP_SUMMARY": str(summary),
            "GITHUB_EVENT_NAME": "schedule",
            "SELF_BUILT_SERVICES": "openbank-document-renderer",
            **{name: step_env(name) for name in DETECT["env"]},
        }
        script = DETECT["run"].replace("${{ github.event_name }}", "schedule")
        assert "${{" not in script, "an expression this harness does not resolve"
        detect = subprocess.run(
            ["bash", "-c", script], cwd=root, env=env, capture_output=True, text=True, check=False
        )
        assert detect.returncode == 0, detect.stderr
        step_outputs = dict(
            line.split("=", 1) for line in output.read_text().splitlines() if "=" in line
        )
        # Job outputs, resolved through the workflow's own mapping.
        outputs = {}
        for name, expression in CHANGES["outputs"].items():
            match = re.fullmatch(r"\$\{\{ steps\.detect\.outputs\.(\w+) \}\}", expression)
            if match:
                outputs[name] = step_outputs.get(match[1], "")
        conclusion = "success"
        job = WORKFLOW["jobs"]["evidence-pending"]
        match = re.fullmatch(r"needs\.changes\.outputs\.(\w+) == 'true'", job["if"])
        assert match and job["needs"] == "changes", "the pending job must depend on detect alone"
        if outputs.get(match[1]) == "true":
            for step in job["steps"]:
                ran = subprocess.run(
                    ["bash", "-e", "-c", step["run"]], env=env, capture_output=True, check=False
                )
                if ran.returncode != 0:
                    conclusion = "failure"
        return outputs, (root / "token").read_text(), conclusion


def scheduled(number: int, conclusion: str) -> dict:
    return {
        "id": number,
        "run_number": number,
        "event": "schedule",
        "status": "completed",
        "conclusion": conclusion,
        "created_at": f"2026-12-26T{number:02d}:23:00Z",
    }


class EvidencePendingTest(unittest.TestCase):
    def test_the_two_empty_outcomes_end_differently_and_neither_builds(self):
        for pending, expected in ((True, "failure"), (False, "success")):
            with self.subTest(pending=pending):
                outputs, _token, conclusion = run_tick(pending)
                self.assertEqual((outputs["services"], outputs["any"]), ("[]", "false"))
                self.assertEqual(conclusion, expected)

    def test_a_pending_tick_continues_the_streak_and_up_to_date_ends_it(self):
        history = [scheduled(4, "failure"), scheduled(1, "failure")]
        pending = STUCK.evaluate([scheduled(7, run_tick(True)[2]), *history])
        self.assertTrue(pending["stuck"])
        self.assertIsNone(pending["close_on"])
        current = STUCK.evaluate([scheduled(7, run_tick(False)[2]), *history])
        self.assertFalse(current["stuck"])
        self.assertEqual(current["close_on"]["id"], 7)

    def test_the_probe_can_read_actions_and_only_the_probe_gets_the_token(self):
        self.assertEqual(run_tick(True)[1], TOKEN)
        self.assertEqual(CHANGES["permissions"].get("actions"), "read")
        self.assertNotIn("GH_TOKEN", DETECT["env"])
        self.assertNotIn("GH_TOKEN", CHANGES.get("env", {}))


if __name__ == "__main__":
    unittest.main()
