#!/usr/bin/env python3
"""Exercise merge-money-path.sh against a local gh fixture. No network or real merges."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "openbank-infra/scripts/merge-money-path.sh"
HEAD = "a" * 40


def decision(login="reviewer", state="APPROVED", sha=HEAD, kind="User"):
    return {"user": {"login": login, "type": kind}, "state": state, "commit_id": sha}


class MoneyPathReviews(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        fake = Path(temp.name) / "gh"
        fake.write_text("""#!/bin/bash
set -eu
case "$1 $2" in
  'repo view') jq -n --arg name "$(sed -n 's/^REPO = "\\(.*\\)"$/\\1/p' .github/scripts/check-agent-pr-guard.py)" '{nameWithOwner:$name}' ;;
  'pr list') jq -n --arg sha "$HEAD" '[{number:42,title:"test",isDraft:false,labels:[{name:"money-path"}],files:[],mergeStateStatus:"CLEAN",headRefOid:$sha}]' ;;
  'pr view') echo green ;;
  'pr merge') [[ "$*" == *"--match-head-commit $HEAD"* ]] || exit 9
              echo MOCK_MERGE ;;
  'api '*/pulls/42) jq -n --arg sha "$LIVE" '{head:{sha:$sha},user:{login:"author"},state:"open",draft:false}' ;;
  'api '*/pulls/42/reviews*) [[ "$*" == *--paginate* && "$*" == *--slurp* ]] || exit 8
                              echo "$REVIEWS" ;;
  'api '*/permission) jq -n --arg p "$PERMISSION" '{permission:$p}' ;;
  *) exit 7 ;;
esac
""")
        fake.chmod(0o700)
        self.env = dict(os.environ, PATH=f"{temp.name}:{os.environ['PATH']}", REPO=str(ROOT), HEAD=HEAD)

    def simulate(self, decisions, permission="write", live=HEAD, merge=True):
        env = dict(self.env, LIVE=live, PERMISSION=permission,
                   REVIEWS=json.dumps([[dict(r, id=i)] for i, r in enumerate(decisions, 1)]))
        return subprocess.run(["bash", str(SCRIPT)] + (["--merge"] if merge else []), cwd=ROOT, env=env,
                              capture_output=True, text=True, timeout=12)

    def test_one_person_can_review_the_current_revision(self):
        for permission in ("admin", "maintain", "write"):
            run = self.simulate([decision(), decision(state="COMMENTED")], permission)
            self.assertEqual(0, run.returncode, run.stderr)
            self.assertIn("approvals=1/1", run.stdout)
            self.assertIn("MOCK_MERGE", run.stdout)

    def test_invalid_or_revoked_approval_does_not_count(self):
        for decisions in ([], [decision("Author")], [decision(kind="Bot")],
                          [decision(sha="b" * 40)], [decision(), decision(state="DISMISSED")],
                          [decision(), decision("other", "CHANGES_REQUESTED")]):
            with self.subTest(decisions=decisions):
                run = self.simulate(decisions)
                self.assertEqual(0, run.returncode, run.stderr)
                self.assertIn("approvals=0/1", run.stdout)
                self.assertNotIn("MOCK_MERGE", run.stdout)

    def test_insufficient_permission_and_dry_run(self):
        for kwargs in ({"permission": "read"}, {"permission": "triage"}, {"merge": False}):
            run = self.simulate([decision()], **kwargs)
            self.assertEqual(0, run.returncode, run.stderr)
            self.assertNotIn("MOCK_MERGE", run.stdout)

    def test_changed_head_aborts(self):
        run = self.simulate([decision()], live="b" * 40)
        self.assertNotEqual(0, run.returncode)
        self.assertNotIn("MOCK_MERGE", run.stdout)


if __name__ == "__main__":
    unittest.main()
