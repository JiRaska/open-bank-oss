#!/usr/bin/env python3
"""Exercise the documentation gate against real PR and synthetic merge commits."""

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest


class ServiceDocsFreshnessTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temporary = tempfile.TemporaryDirectory(prefix="service-docs-git-")
        cls.addClassCleanup(temporary.cleanup)
        cls.repo = Path(temporary.name) / "repo"
        cls.repo.mkdir()
        cls.env = {
            **os.environ,
            "GIT_CONFIG_GLOBAL": os.devnull,
            "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_AUTHOR_NAME": "CI Fixture",
            "GIT_AUTHOR_EMAIL": "fixture@example.invalid",
            "GIT_COMMITTER_NAME": "CI Fixture",
            "GIT_COMMITTER_EMAIL": "fixture@example.invalid",
        }
        cls.git("init", "--initial-branch=main")
        cls.script = cls.repo / ".github/scripts/check-service-docs-freshness.py"
        cls.script.parent.mkdir(parents=True)
        shutil.copyfile(Path(__file__).with_name("check-service-docs-freshness.py"), cls.script)
        for name in ("alpha", "beta"):
            cls.write(f"openbank-{name}-service/build.gradle.kts", 'plugins { id("openbank.quarkus-service") }\ndependencies { implementation(project(":openbank-libs-runtime")) }\n')
            cls.write(f"openbank-{name}-service/src/main/App.kt", "initial\n")
            cls.write(f"openbank-{name}-service/src/main/resources/docs/README.md", "Initial docs\n")
        cls.write("openbank-libs-runtime/src/main/Shared.kt", "initial\n")
        cls.write("openbank-libs-iso20022/src/main/Message.kt", "initial\n")
        cls.write("openbank-libs-testing/src/main/Fixture.kt", "initial\n")
        cls.write("openbank-libs/docs/README.md", "Initial shared docs\n")
        cls.base = cls.commit("initial fixture")

        cls.git("checkout", "-b", "documented-pr")
        cls.write("openbank-alpha-service/src/main/App.kt", "new behavior\n")
        cls.write("openbank-alpha-service/src/main/resources/docs/README.md", "New behavior documented\n")
        cls.write("openbank-libs-runtime/src/main/Shared.kt", "new shared behavior\n")
        cls.write("openbank-libs/docs/README.md", "New shared behavior documented\n")
        cls.documented = cls.commit("document production changes")

        cls.git("checkout", "-b", "undocumented-pr", cls.base)
        cls.write("openbank-alpha-service/src/main/App.kt", "undocumented\n")
        cls.undocumented = cls.commit("missing service docs")

        cls.git("checkout", "-b", "undocumented-libs-pr", cls.base)
        cls.write("openbank-libs-runtime/src/main/Shared.kt", "undocumented shared behavior\n")
        cls.undocumented_libs = cls.commit("missing shared docs")

        cls.git("checkout", "-b", "libs-testing-only-pr", cls.base)
        cls.write("openbank-libs-testing/src/main/Fixture.kt", "changed test fixture\n")
        cls.libs_testing_only = cls.commit("test-support library change without docs")

        cls.git("checkout", "-b", "libs-testing-and-runtime-pr", cls.base)
        cls.write("openbank-libs-testing/src/main/Fixture.kt", "changed test fixture\n")
        cls.write("openbank-libs-runtime/src/main/Shared.kt", "undocumented shared behavior\n")
        cls.libs_testing_and_runtime = cls.commit("test-support plus runtime change without docs")

        cls.git("checkout", "-b", "undocumented-iso20022-pr", cls.base)
        cls.write("openbank-libs-iso20022/src/main/Message.kt", "changed message\n")
        cls.undocumented_iso20022 = cls.commit("missing ISO 20022 docs")

        cls.git("checkout", "-b", "deleted-service-pr", cls.base)
        cls.git("rm", "openbank-alpha-service/src/main/App.kt")
        cls.git("commit", "-m", "delete service behavior without documentation")
        cls.deleted_service = cls.git("rev-parse", "HEAD")

        cls.git("checkout", "-b", "moved-service-pr", cls.base)
        cls.git("mv", "openbank-alpha-service/src/main/App.kt", "openbank-alpha-service/removed-app.txt")
        cls.git("commit", "-m", "move service behavior out of production without documentation")
        cls.moved_service = cls.git("rev-parse", "HEAD")

        cls.git("checkout", "-b", "deleted-libs-pr", cls.base)
        cls.git("rm", "openbank-libs-runtime/src/main/Shared.kt")
        cls.git("commit", "-m", "delete shared behavior without documentation")
        cls.deleted_libs = cls.git("rev-parse", "HEAD")

        cls.git("checkout", "-b", "deleted-doc-with-code-pr", cls.base)
        cls.git("rm", "openbank-alpha-service/src/main/resources/docs/README.md")
        cls.write("openbank-alpha-service/src/main/App.kt", "new behavior with removed docs\n")
        cls.git("add", "--", "openbank-alpha-service/src/main/App.kt")
        cls.git("commit", "-m", "delete service docs while changing code")
        cls.deleted_doc_with_code = cls.git("rev-parse", "HEAD")

        cls.git("checkout", "-b", "deleted-only-service-doc-pr", cls.base)
        cls.git("rm", "openbank-alpha-service/src/main/resources/docs/README.md")
        cls.git("commit", "-m", "delete only authored service documentation")
        cls.deleted_only_service_doc = cls.git("rev-parse", "HEAD")

        cls.git("checkout", "-b", "empty-service-doc-pr", cls.base)
        cls.write("openbank-alpha-service/src/main/resources/docs/README.md", "")
        cls.git("add", "--", "openbank-alpha-service/src/main/resources/docs/README.md")
        cls.git("commit", "-m", "empty authored service documentation")
        cls.empty_service_doc = cls.git("rev-parse", "HEAD")

        cls.git("checkout", "-b", "deleted-shared-doc-with-code-pr", cls.base)
        cls.git("rm", "openbank-libs/docs/README.md")
        cls.write("openbank-libs-runtime/src/main/Shared.kt", "new shared behavior with removed docs\n")
        cls.git("add", "--", "openbank-libs-runtime/src/main/Shared.kt")
        cls.git("commit", "-m", "delete shared docs while changing code")
        cls.deleted_shared_doc_with_code = cls.git("rev-parse", "HEAD")

        cls.git("checkout", "-b", "new-undocumented-service-pr", cls.base)
        cls.add_service("delta", docs=None)
        cls.new_undocumented_service = cls.git("rev-parse", "HEAD")

        cls.git("checkout", "-b", "new-documented-service-pr", cls.base)
        cls.add_service("delta", docs="Delta docs\n")
        cls.new_documented_service = cls.git("rev-parse", "HEAD")

        cls.git("checkout", "main")
        cls.write("openbank-beta-service/src/main/App.kt", "unrelated main change\n")
        cls.commit("main advances after PR opens")
        # A service that lands on main after the PR was cut: the synthetic merge checkout has it,
        # the PR head does not.
        cls.add_service("gamma", docs="Gamma docs\n")
        cls.git("merge", "--no-ff", "documented-pr", "-m", "synthetic PR merge")

    @classmethod
    def git(cls, *args):
        return subprocess.check_output(
            ["git", "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", *args],
            cwd=cls.repo, env=cls.env, text=True, stderr=subprocess.DEVNULL,
        ).strip()

    @classmethod
    def write(cls, relative, content):
        target = cls.repo / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content)

    @classmethod
    def add_service(cls, name, docs):
        module = f"openbank-{name}-service"
        files = {
            f"{module}/build.gradle.kts": 'plugins { id("openbank.quarkus-service") }\ndependencies { implementation(project(":openbank-libs-runtime")) }\n',
            f"{module}/src/main/App.kt": "initial\n",
        }
        if docs is not None:
            files[f"{module}/src/main/resources/docs/README.md"] = docs
        for path, content in files.items():
            cls.write(path, content)
        cls.git("add", "--", *files)
        cls.git("commit", "-m", f"add {name} service")

    @classmethod
    def commit(cls, message):
        cls.git(
            "add", "--", ".github/scripts/check-service-docs-freshness.py",
            "openbank-alpha-service/build.gradle.kts",
            "openbank-alpha-service/src/main/App.kt",
            "openbank-alpha-service/src/main/resources/docs/README.md",
            "openbank-beta-service/build.gradle.kts",
            "openbank-beta-service/src/main/App.kt",
            "openbank-beta-service/src/main/resources/docs/README.md",
            "openbank-libs-runtime/src/main/Shared.kt",
            "openbank-libs-iso20022/src/main/Message.kt", "openbank-libs-testing/src/main/Fixture.kt",
            "openbank-libs/docs/README.md",
        )
        cls.git("commit", "-m", message)
        return cls.git("rev-parse", "HEAD")

    def gate(self, *args):
        return subprocess.run(
            [sys.executable, str(self.script), "--base", self.base, *args],
            cwd=self.repo.parent, env=self.env, capture_output=True, text=True,
        )

    def test_pr_head_excludes_main_changes_from_synthetic_merge(self):
        result = self.gate("--head", self.documented)
        self.assertEqual(0, result.returncode, result.stderr)
        wrong_head = self.gate("--head", "HEAD")
        self.assertEqual(1, wrong_head.returncode)
        self.assertIn("openbank-beta-service", wrong_head.stderr)

    def test_service_landed_on_main_after_the_pr_was_cut_is_not_a_failure(self):
        gamma = "openbank-gamma-service/build.gradle.kts"
        self.assertTrue((self.repo / gamma).is_file())
        self.assertEqual("", self.git("ls-tree", "--name-only", self.documented, "--", gamma))
        result = self.gate("--head", self.documented)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_new_service_without_documentation_fails(self):
        result = self.gate("--head", self.new_undocumented_service)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-delta-service", result.stderr)

    def test_new_service_with_documentation_passes(self):
        result = self.gate("--head", self.new_documented_service)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_undocumented_service_change_fails(self):
        result = self.gate("--head", self.undocumented)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-alpha-service", result.stderr)

    def test_undocumented_shared_change_fails(self):
        result = self.gate("--head", self.undocumented_libs)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-libs/docs/*.md", result.stderr)

    def test_test_support_library_change_needs_no_shared_docs(self):
        result = self.gate("--head", self.libs_testing_only)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_test_support_change_does_not_excuse_a_runtime_change(self):
        result = self.gate("--head", self.libs_testing_and_runtime)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-libs/docs/*.md", result.stderr)

    def test_undocumented_iso20022_change_fails(self):
        result = self.gate("--head", self.undocumented_iso20022)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-libs/docs/*.md", result.stderr)

    def test_deleted_service_code_requires_documentation(self):
        result = self.gate("--head", self.deleted_service)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-alpha-service", result.stderr)

    def test_moved_service_code_requires_documentation(self):
        result = self.gate("--head", self.moved_service)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-alpha-service", result.stderr)

    def test_deleted_shared_code_requires_documentation(self):
        result = self.gate("--head", self.deleted_libs)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-libs/docs/*.md", result.stderr)

    def test_deleting_service_documentation_does_not_satisfy_freshness(self):
        result = self.gate("--head", self.deleted_doc_with_code)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-alpha-service", result.stderr)

    def test_every_runnable_service_retains_authored_documentation(self):
        result = self.gate("--head", self.deleted_only_service_doc)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-alpha-service", result.stderr)

    def test_empty_authored_documentation_is_not_coverage(self):
        result = self.gate("--head", self.empty_service_doc)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-alpha-service", result.stderr)

    def test_deleting_shared_documentation_does_not_satisfy_freshness(self):
        result = self.gate("--head", self.deleted_shared_doc_with_code)
        self.assertEqual(1, result.returncode)
        self.assertIn("openbank-libs/docs/*.md", result.stderr)

    def test_missing_pr_head_does_not_default_to_checkout(self):
        self.assertEqual(2, self.gate().returncode)

    def test_unknown_pr_head_is_not_a_pass(self):
        self.assertEqual(2, self.gate("--head", "missing-ref").returncode)

    def test_workflow_skips_documentation_gate_after_admission_refusal(self):
        workflow = (Path(__file__).parents[1] / "workflows/services-ci.yml").read_text()
        step = re.search(
            r"(?m)^      - name: Require service documentation with production changes\n"
            r"        if: (.+)$",
            workflow,
        )
        self.assertIsNotNone(step)
        self.assertIn("steps.admit.outputs.proceed == 'true'", step.group(1))


if __name__ == "__main__":
    unittest.main()
