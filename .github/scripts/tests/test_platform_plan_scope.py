# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import importlib.util
import pathlib
import subprocess
import sys
import tempfile
import unittest

import yaml

SCRIPT = pathlib.Path(__file__).resolve().parents[1] / "platform-plan-scope.py"
sys.path.insert(0, str(SCRIPT.parent))
from gatelib import hermetic_git_env

SPEC = importlib.util.spec_from_file_location("platform_plan_scope", SCRIPT)
scope = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(scope)
BASE = "a" * 40


class PlatformPlanScopeTest(unittest.TestCase):
    def git_fixture(self, paths, *, parent=BASE, missing=False, fetch_fails=False):
        calls = []

        def run(*args):
            calls.append(args)
            if args[0] == "rev-parse":
                return parent.encode() + b"\n"
            if args[0] == "cat-file" and missing:
                raise subprocess.CalledProcessError(1, args)
            if args[0] == "fetch" and fetch_fails:
                raise subprocess.CalledProcessError(1, args)
            if args[0] == "diff":
                self.assertIn("--no-renames", args)
                self.assertEqual(args[-2:], (BASE, "HEAD"))
                return paths
            return b""

        return run, calls

    def test_only_exact_recipe_is_exempt(self):
        for event in ("pull_request", "push"):
            for paths in (scope.RECIPE + b"\0", b""):
                run, _ = self.git_fixture(paths)
                self.assertEqual(scope.needs_plan(event, BASE, run), not paths)

    def test_mixed_rename_unknown_and_workflow_changes_still_plan(self):
        root = b"openbank-infra/aws/envs/sandbox-platform/"
        for other in (root + b"main.tf", root + b"runner-image/variables.tf",
                      root + b"unknown", b".github/workflows/platform-tofu.yml",
                      b"docs/old-Dockerfile"):
            for paths in (other + b"\0", scope.RECIPE + b"\0" + other + b"\0",
                          other + b"\0" + scope.RECIPE + b"\0"):
                run, _ = self.git_fixture(paths)
                self.assertTrue(scope.needs_plan("pull_request", BASE, run))

    def test_real_git_rename_from_platform_input_cannot_hide_deletion(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            def run(*args):
                return subprocess.check_output(["git", "-C", tmp, *args], stderr=subprocess.DEVNULL, env=hermetic_git_env())
            run("init")
            original = root / "openbank-infra/aws/envs/sandbox-platform/main.tf"
            original.parent.mkdir(parents=True)
            original.write_text("synthetic")
            run("add", str(original))
            run("commit", "-m", "base")
            base = run("rev-parse", "HEAD").decode().strip()
            recipe = root / scope.RECIPE.decode()
            recipe.parent.mkdir()
            run("mv", str(original), str(recipe))
            run("commit", "-m", "rename")
            self.assertTrue(scope.needs_plan("push", base, run))
            parent = run("rev-parse", "HEAD").decode().strip()
            recipe.write_text("synthetic updated")
            run("add", str(recipe))
            run("commit", "-m", "recipe only")
            self.assertFalse(scope.needs_plan("push", parent, run))

    def test_fetch_failure_and_unexpected_pr_base_fail_closed(self):
        run, calls = self.git_fixture(scope.RECIPE + b"\0", missing=True, fetch_fails=True)
        self.assertTrue(scope.needs_plan("push", BASE, run))
        self.assertIn(("fetch", "--no-tags", "--depth=1", "origin", BASE), calls)
        run, _ = self.git_fixture(scope.RECIPE + b"\0", missing=True)
        self.assertFalse(scope.needs_plan("push", BASE, run))
        run, calls = self.git_fixture(scope.RECIPE + b"\0", parent="b" * 40)
        self.assertTrue(scope.needs_plan("pull_request", BASE, run))
        self.assertEqual(calls, [("rev-parse", "HEAD^1")])

    def test_binding_runs_trusted_base_helper_and_absent_helper_fails_closed(self):
        choice = yaml.safe_load((SCRIPT.parents[1] / "workflows/platform-tofu.yml").read_text())["jobs"]["scope"]
        step = next(step for step in choice["steps"] if step.get("id") == "scope")
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            env = hermetic_git_env()
            def run(*args):
                return subprocess.check_output(["git", "-C", tmp, *args], stderr=subprocess.DEVNULL, env=env)
            run("init")
            recipe = root / scope.RECIPE.decode()
            recipe.parent.mkdir(parents=True)
            recipe.write_text("before")
            run("add", str(recipe))
            run("commit", "-m", "old base without helper")
            old = run("rev-parse", "HEAD").decode().strip()
            helper = root / ".github/scripts/platform-plan-scope.py"
            helper.parent.mkdir(parents=True)
            helper.write_text(SCRIPT.read_text())
            run("add", str(helper))
            run("commit", "-m", "trusted helper")
            trusted = run("rev-parse", "HEAD").decode().strip()
            helper.write_text("raise SystemExit('untrusted helper must not run')\n")
            recipe.write_text("after")
            run("add", str(helper), str(recipe))
            run("commit", "-m", "untrusted candidate")
            output = root / "github-output"
            for base, expected in ((old, "true"), (trusted, "true"), ("b" * 40, "true"), ("invalid", "true")):
                output.write_text("")
                result = subprocess.run(
                    ["bash", "-c", step["run"]], cwd=root,
                    env={**env, "BASE_SHA": base, "GITHUB_EVENT_NAME": "push",
                         "GITHUB_OUTPUT": str(output), "RUNNER_TEMP": tmp},
                    capture_output=True, check=False,
                )
                self.assertEqual(result.returncode, 0)
                self.assertEqual(output.read_text(), f"plan={expected}\n")
            run("checkout", "--detach", trusted)
            recipe.write_text("valid recipe-only change")
            run("add", str(recipe))
            run("commit", "-m", "valid recipe only")
            output.write_text("")
            result = subprocess.run(
                ["bash", "-c", step["run"]], cwd=root,
                env={**env, "BASE_SHA": trusted, "GITHUB_EVENT_NAME": "push",
                     "GITHUB_OUTPUT": str(output), "RUNNER_TEMP": tmp},
                capture_output=True, check=False,
            )
            self.assertEqual(result.returncode, 0)
            self.assertEqual(output.read_text(), "plan=false\n")

    def test_manual_dispatch_never_uses_scope_and_no_cloud_credentials(self):
        source = SCRIPT.parents[1] / "workflows/platform-tofu.yml"
        jobs = yaml.safe_load(source.read_text())["jobs"]
        self.assertEqual(jobs["scope"]["permissions"], {"contents": "read"})
        self.assertNotIn("secrets.", str(jobs["scope"]))
        self.assertNotIn("AWS_REGION", yaml.safe_load(source.read_text())["env"])
        self.assertEqual(jobs["apply"]["if"],
                         "github.event_name == 'workflow_dispatch' && inputs.scope != 'mobsf-ecr-plan'")
        self.assertIn("inputs.scope == 'mobsf-ecr-plan'", jobs["plan"]["if"])
        self.assertNotIn("needs", jobs["apply"])
        self.assertEqual(jobs["scope"]["if"], "github.event_name != 'workflow_dispatch'")
        self.assertIn("needs.scope.result != 'success'", jobs["plan"]["if"])
        self.assertIn("needs.scope.outputs.plan != 'false'", jobs["plan"]["if"])
        self.assertIn("github.event_name != 'workflow_dispatch'", jobs["plan"]["if"])
        run, calls = self.git_fixture(scope.RECIPE + b"\0")
        self.assertTrue(scope.needs_plan("workflow_dispatch", BASE, run))
        self.assertEqual(calls, [])


if __name__ == "__main__":
    unittest.main()
