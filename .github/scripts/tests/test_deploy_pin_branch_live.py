"""check-deploy-pin-branch-live.sh: a fetch that cannot complete is red and says "could not look".

#19350. Drives the real script against throwaway git repositories; the fetch command is swapped
for a stub through GATE_FETCH_CMD, so no network is involved.
"""

from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[1]
LIVE = SCRIPTS / "check-deploy-pin-branch-live.sh"
CLEAN_BASE = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
GIT_ENV = {"GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@example.invalid",
           "GIT_COMMITTER_NAME": "t", "GIT_COMMITTER_EMAIL": "t@example.invalid"}

CLEAN = {**CLEAN_BASE, **GIT_ENV}


def git(cwd, *args):
    subprocess.run(["git", "-C", str(cwd), "-c", "commit.gpgsign=false", *args], check=True,
                   capture_output=True, env=CLEAN)


class LiveFetchTest(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        remote, self.work = self.tmp / "remote.git", self.tmp / "work"
        subprocess.run(["git", "init", "-q", "--bare", "-b", "main", str(remote)], check=True)
        git(self.tmp, "clone", "-q", str(remote), str(self.work))
        git(self.work, "checkout", "-q", "-b", "main")
        (self.work / "README.md").write_text("main\n")
        git(self.work, "add", "README.md")
        git(self.work, "commit", "-qm", "main")
        git(self.work, "push", "-q", "origin", "main")
        # A deploy branch whose tip is NOT a valid pin commit: a genuine contract violation.
        git(self.work, "checkout", "-q", "-b", "deploy/sandbox")
        (self.work / "evil.yaml").write_text("x: 1\n")
        git(self.work, "add", "evil.yaml")
        git(self.work, "commit", "-qm", "outside pins")
        git(self.work, "push", "-q", "origin", "deploy/sandbox")
        scripts = self.work / ".github/scripts"
        scripts.mkdir(parents=True)
        for name in ("check-deploy-pin-branch.py", "check-deploy-holds.py", "platform-direct-pin.py", "platform-direct-pin-policy.json"):
            shutil.copy(SCRIPTS / name, scripts / name)
        self.stub = self.tmp / "fetch-stub.sh"
        self.counter = self.tmp / "count"

    def stub_fetch(self, failures: int) -> None:
        """A `git` stand-in that fails its first `failures` fetches, then delegates to real git."""
        self.stub.write_text(
            "#!/bin/sh\n"
            f"n=$(cat '{self.counter}' 2>/dev/null || echo 0); n=$((n+1)); echo $n > '{self.counter}'\n"
            f"if [ \"$n\" -le {failures} ]; then echo 'fatal: could not fetch X from promisor remote' >&2; exit 128; fi\n"
            'exec git "$@"\n')
        self.stub.chmod(0o755)

    def stub_hang(self) -> Path:
        """A command that never answers (a blackholed connect): the wall-clock limit must kill it."""
        hang = self.tmp / "hang-stub.sh"
        hang.write_text(f"#!/bin/sh\necho x >> '{self.counter}'\nexec sleep 30\n")
        hang.chmod(0o755)
        return hang

    def run_live(self, **extra):
        env = {**CLEAN, "GATE_FETCH_CMD": str(self.stub), "GATE_FETCH_RETRY_DELAY": "0", **extra}
        return subprocess.run(["bash", str(LIVE)], cwd=self.work, env=env, capture_output=True,
                              text=True, timeout=120)

    def test_persistent_fetch_failure_is_red_and_could_not_look(self) -> None:
        self.stub_fetch(failures=99)
        result = self.run_live()
        out = result.stdout + result.stderr
        self.assertEqual(result.returncode, 1, out)
        self.assertIn("could not look", out)
        self.assertIn("COULD NOT REACH THE REMOTE", out)
        self.assertIn("GATE_VERDICT=NOT_EVALUATED", out)
        self.assertEqual(int(self.counter.read_text()), 2, "exactly two bounded attempts")

    def test_one_failure_then_success_reaches_the_real_check(self) -> None:
        self.stub_fetch(failures=1)
        result = self.run_live()
        out = result.stdout + result.stderr
        self.assertNotIn("could not look", out)
        self.assertNotIn("NOT_EVALUATED", out)
        # The retry succeeded, so the real contract check ran, and it still flags the bad tip.
        self.assertEqual(result.returncode, 1, out)
        self.assertIn("outside pins/", out)

    def assert_could_not_look(self, result, started):
        out = result.stdout + result.stderr
        self.assertEqual(result.returncode, 1, out)
        self.assertIn("could not look", out)
        self.assertIn("COULD NOT REACH THE REMOTE", out)
        self.assertIn("GATE_VERDICT=NOT_EVALUATED", out)
        self.assertLess(time.monotonic() - started, 25, "the limit did not bound the call")

    def test_ls_remote_failure_is_could_not_look(self) -> None:
        self.stub_fetch(failures=99)
        started = time.monotonic()
        result = self.run_live(GATE_LSREMOTE_CMD=str(self.stub))
        self.assert_could_not_look(result, started)
        self.assertEqual(int(self.counter.read_text()), 2, "exactly two ls-remote attempts")

    def test_ls_remote_blackhole_is_bounded(self) -> None:
        started = time.monotonic()
        result = self.run_live(GATE_LSREMOTE_CMD=str(self.stub_hang()), GATE_LSREMOTE_LIMIT="1")
        self.assert_could_not_look(result, started)
        self.assertEqual(len(self.counter.read_text().split()), 2)

    def test_fetch_blackhole_is_bounded(self) -> None:
        started = time.monotonic()
        result = self.run_live(GATE_FETCH_CMD=str(self.stub_hang()), GATE_FETCH_LIMIT="1")
        self.assert_could_not_look(result, started)

    def test_reachable_remote_with_missing_branch_keeps_its_meaning(self) -> None:
        git(self.work, "push", "-q", "origin", "--delete", "deploy/sandbox")
        self.stub_fetch(failures=0)
        result = self.run_live()
        out = result.stdout + result.stderr
        self.assertEqual(result.returncode, 1, out)
        self.assertIn("not bootstrapped", out)
        self.assertNotIn("COULD NOT REACH", out)
        self.assertNotIn("could not look", out)


if __name__ == "__main__":
    unittest.main()
