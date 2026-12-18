# SPDX-License-Identifier: Apache-2.0
"""Exercise the merge train's trusted source check with real Git objects."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from runpy import run_path
from unittest.mock import patch


MODULE = run_path(str(Path(__file__).with_name("merge-train.py")))
CHECK = MODULE["trusted_source_tree_error"]
LITERAL = "ExampleOrg/private-app-fixture"


class TrustedSourceTreeTest(unittest.TestCase):
    def git(self, cwd, *args):
        return subprocess.check_output(
            ["git", "-c", "user.name=Test fixture", "-c", "user.email=fixture@example.invalid",
             "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", *args],
            cwd=cwd, text=True,
            env={key: value for key, value in os.environ.items() if not key.startswith("GIT_")},
        ).strip()

    def commit(self, cwd, message, *files):
        self.git(cwd, "add", "--", *files)
        self.git(cwd, "commit", "-qm", message)
        return self.git(cwd, "rev-parse", "HEAD")

    def test_exact_pinned_objects_and_missing_inputs(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            subject = root / "subject"
            reader = root / "reader"
            for repo in (subject, reader):
                repo.mkdir()
                self.git(repo, "init", "-q")
            (subject / "policy.txt").write_text("ordinary source\n")
            clean = self.commit(subject, "clean", "policy.txt")
            (subject / "policy.txt").write_text(LITERAL.upper() + "\n")
            (subject / ".gitattributes").write_text("policy.txt -diff\n")
            found = self.commit(subject, "match", "policy.txt", ".gitattributes")

            self.assertIsNone(CHECK(clean, str(subject), LITERAL, str(reader)))
            reason = CHECK(found, str(subject), LITERAL, str(reader))
            self.assertEqual(reason, "trusted source check found a private repository identifier")
            self.assertFalse((reader / "policy.txt").exists())
            self.assertIsNone(CHECK(clean, str(subject), LITERAL, str(reader)))
            self.assertIsNotNone(CHECK(clean, str(subject), "", str(reader)))
            self.assertIsNotNone(CHECK("f" * 40, str(subject), LITERAL, str(reader)))
            self.assertIsNotNone(CHECK("--cached", str(subject), LITERAL, str(reader)))

    def test_merge_admission_uses_independent_source_verdict(self):
        github = MODULE["GitHub"]("ExampleOrg/public", "main", "")
        github.checks = lambda _sha: {"all-green": "success"}
        rules = [{"type": "required_status_checks",
                  "parameters": {"required_status_checks": [{"context": "all-green"}]}}]
        source_failure = "trusted source check found a private repository identifier"
        called = []

        def check(sha, remote, literal):
            called.append((sha, remote, literal))
            return source_failure

        head = "b" * 40
        with patch.dict(MODULE["GitHub"].unverified.__globals__, {
            "api": lambda *args: (200, rules),
            "trusted_source_tree_error": check,
        }), patch.dict("os.environ", {"APP_REPO": LITERAL}):
            self.assertEqual(github.unverified(head, guard=False), source_failure)
            self.assertEqual(github.unverified(head, guard=False), source_failure)

        self.assertEqual(called, [(head, "https://github.com/ExampleOrg/public.git", LITERAL)])


if __name__ == "__main__":
    unittest.main()
