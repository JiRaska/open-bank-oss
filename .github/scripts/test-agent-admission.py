#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Exercise admission boundaries and workflow wiring without credentials or network."""
import importlib.util
import json
import os
import runpy
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import yaml

spec = importlib.util.spec_from_file_location('admission', Path(__file__).with_name('agent-admission.py'))
admission = importlib.util.module_from_spec(spec)
spec.loader.exec_module(admission)


def pr(number, branch='agent/fix', **extra):
    item = dict(number=number, head={'ref': branch}, state='open', created_at='2026-10-03T20:00:00Z')
    item.update(extra)
    return item


class AdmissionTest(unittest.TestCase):
    prefixes = ('agent/', 'codex/')
    limit = 5
    cutoff = '2026-10-03T19:00:00Z'

    def test_exception_is_identity_bound_expiring_and_does_not_create_capacity(self):
        from datetime import datetime, timezone
        entry = dict(pr=12587, repository='JiRaska/open-bank-oss',
                     branch='codex/docs-fleet-ci', expires_at='2026-10-17T00:00:00Z', reason='approved')
        target = pr(12587, entry['branch'])
        target['head']['repo'] = {'full_name': entry['repository']}
        pages = [[pr(1), pr(2), pr(3), target]]
        now = datetime(2026, 10, 10, tzinfo=timezone.utc)
        self.assertEqual(admission.admit_current_pr(pages, self.prefixes, 3, 12587, self.cutoff, [entry], now), (True, 4))
        self.assertEqual(admission.admit(pages, self.prefixes, 3), (False, 4))
        for field, value in [('pr', 12481), ('branch', 'codex/other'), ('repository', 'fork/open-bank-oss')]:
            wrong = dict(entry, **{field: value})
            self.assertEqual(admission.admit_current_pr(pages, self.prefixes, 3, 12587, self.cutoff, [wrong], now), (False, 4))
        expired = datetime(2026, 10, 17, tzinfo=timezone.utc)
        self.assertEqual(admission.admit_current_pr(pages, self.prefixes, 3, 12587, self.cutoff, [entry], expired), (False, 4))
        self.assertEqual(admission.admit_current_pr(pages, self.prefixes, 3, 12587, self.cutoff, [], now), (False, 4))

    def test_proposed_exceptions_are_isolated_and_keep_queue_capacity(self):
        from datetime import datetime, timezone
        entries = admission.load_exceptions()
        self.assertEqual({entry['pr'] for entry in entries},
                         {12587, 12551, 12636, 12647, 12717, 12747, 12753, 12755, 12758, 12767, 12768, 12769})
        targets = [pr(entry['pr'], entry['branch'], head={
            'ref': entry['branch'], 'repo': {'full_name': entry['repository']}
        }) for entry in entries]
        pages = [[pr(1), pr(2), pr(3), *targets, pr(12588, 'codex/other')]]
        now = datetime(2026, 10, 12, tzinfo=timezone.utc)
        # Past every entry's expiry: the five 2026-10-17 proposals AND the seven 2026-10-24
        # owner-directed batch entries must ALL stop admitting when expired.
        expired = datetime(2026, 10, 25, tzinfo=timezone.utc)
        self.assertEqual(admission.admit(pages, self.prefixes, self.limit), (False, 16))
        for target in targets:
            number = target['number']
            rank = sum(item['number'] <= number for item in pages[0])
            with self.subTest(number=number):
                self.assertEqual(admission.admit_current_pr(
                    pages, self.prefixes, self.limit, number, self.cutoff, entries, now), (True, rank))
                # Refusal without one's OWN exception only binds past the rank limit: at
                # rank <= limit the PR self-admits regardless of policy (the exception is
                # load-bearing only for rank > limit).
                refused = (False, rank) if rank > self.limit else (True, rank)
                for policy in ([], [entry for entry in entries if entry['pr'] != number]):
                    self.assertEqual(admission.admit_current_pr(
                        pages, self.prefixes, self.limit, number, self.cutoff, policy, now), refused)
                # An expired exception likewise only refuses past the rank limit.
                self.assertEqual(admission.admit_current_pr(
                    pages, self.prefixes, self.limit, number, self.cutoff, entries, expired), refused)
                for field, value in [('branch', 'codex/other'), ('repository', 'fork/open-bank-oss')]:
                    wrong = [dict(entry, **{field: value}) if entry['pr'] == number else entry for entry in entries]
                    self.assertEqual(admission.admit_current_pr(
                        pages, self.prefixes, self.limit, number, self.cutoff, wrong, now), refused)
        for number, rank in ((12509, 6), (12588, 6)):
            # The support PR and unrelated later work cannot borrow this exception — at rank
            # > limit only the identity-bound exception admits.
            candidate_pages = [[pr(1), pr(2), pr(3), pr(4), pr(5), pr(number, 'codex/other')]] if number == 12509 else pages
            self.assertEqual(admission.admit_current_pr(
                candidate_pages, self.prefixes, self.limit, number, self.cutoff, entries, now), (False, rank))

    def test_malformed_exception_policy_fails_closed(self):
        import tempfile
        entries = [None, {}, [{'pr': True}], [dict(pr=12587, repository='x', branch='x',
                   expires_at='bad', reason='approved')]]
        for entry in entries:
            with self.subTest(entry=entry), tempfile.NamedTemporaryFile(mode='w', suffix='.yaml') as rules:
                yaml.safe_dump({'autonomous_agent_prs': {'one_time_wip_exceptions': entry}}, rules)
                rules.flush()
                with self.assertRaises(ValueError):
                    admission.load_exceptions(rules.name)

    def test_code_ci_runs_only_for_code_events_with_trusted_pr_admission(self):
        workflow = yaml.safe_load((Path(__file__).parents[1] / 'workflows/ci.yml').read_text())
        steps = [s for s in workflow['jobs']['agent-admission']['steps'] if not s.get('name', '').startswith(('quota-meter', 'gh-call-counter'))]
        checkout = steps[0]
        admission = steps[1]
        triggers = workflow.get('on', workflow.get(True))
        self.assertEqual(set(triggers), {'push', 'pull_request'})
        self.assertEqual(triggers['push']['branches'], ['main'])
        self.assertEqual(checkout['if'], "github.event_name == 'pull_request'")
        self.assertEqual(checkout['with']['ref'], '${{ github.event.pull_request.base.ref }}')
        self.assertIn("= 'push'", admission['run'])
        self.assertIn('--current-pr "$PR_NUMBER"', admission['run'])

    def test_admission_warns_on_low_core_quota_without_an_extra_api_call(self):
        workflow = yaml.safe_load((Path(__file__).parents[1] / 'workflows/ci.yml').read_text())
        step = next(s for s in workflow['jobs']['agent-admission']['steps'] if s.get('name') == 'quota-meter start')
        self._assert_meter_warns(step)

    def test_every_quota_meter_step_warns_on_low_core_quota(self):
        # Early detection of the installation-quota bursts measured 2026-11-10..12: every meter,
        # start AND end, in the three lanes that spend the quota, warns at <=20% remaining.
        seen = 0
        for name in ('ci.yml', 'services-ci.yml', 'security.yml'):
            workflow = yaml.safe_load((Path(__file__).parents[1] / 'workflows' / name).read_text())
            for job_id, job in workflow['jobs'].items():
                for step in job.get('steps', []):
                    if step.get('name', '').startswith('quota-meter'):
                        seen += 1
                        with self.subTest(workflow=name, job=job_id, step=step['name']):
                            self._assert_meter_warns(step)
        self.assertGreaterEqual(seen, 9)

    def _assert_meter_warns(self, step):
        probe = '''gh() {
            printf '%s\n' "$1 $2" >> "$METER_CALLS"
            if [ "$METER_FAIL" = true ]; then return 1; fi
            jq -r "$4" <<< "$METER_PAYLOAD"
        }
''' + step['run']
        cases = [(1001, 5000, False, False), (1000, 5000, False, True),
                 (200, 1000, False, True), (None, 5000, False, False), (0, 5000, True, False)]
        for remaining, limit, unavailable, warns in cases:
            with self.subTest(remaining=remaining, limit=limit, unavailable=unavailable), tempfile.TemporaryDirectory() as tmp:
                calls = Path(tmp) / 'calls'
                summary = Path(tmp) / 'summary'
                payload = {'resources': {'core': {'used': limit - (remaining or 0), 'remaining': remaining,
                                                  'limit': limit, 'reset': 123}}}
                env = dict(os.environ, METER_CALLS=str(calls), METER_FAIL=str(unavailable).lower(),
                           METER_PAYLOAD=json.dumps(payload), GITHUB_STEP_SUMMARY=str(summary),
                           GITHUB_WORKFLOW='CI', GITHUB_JOB='agent-admission')
                result = subprocess.run(['bash', '-e', '-c', probe], env=env, capture_output=True, text=True, check=True)
                self.assertEqual(calls.read_text(), 'api rate_limit\n')
                self.assertIn('::notice title=quota-meter::', result.stdout)
                self.assertEqual('::warning title=GitHub API quota nearing exhaustion::' in result.stdout, warns)
                if unavailable:
                    phase = step['name'].split()[-1]
                    self.assertIn(f'{phase} unavailable', summary.read_text())

    def test_services_ci_admission_reads_current_trusted_base(self):
        workflow = yaml.safe_load((Path(__file__).parents[1] / 'workflows/services-ci.yml').read_text())
        steps = [s for s in workflow['jobs']['changes']['steps'] if not s.get('name', '').startswith(('quota-meter', 'gh-call-counter'))]
        # The draft hold runs before the trusted-base checkout. It may, because it uses only the event
        # payload: no action, no checked-out code and no credential.
        hold = steps.pop(0)
        self.assertEqual(hold['name'], 'Hold service builds while this PR is a draft')
        self.assertLessEqual(set(hold), {'name', 'if', 'run'})
        # One literal message and a failing exit: no expression, substitution or further command.
        self.assertRegex(hold['run'], r'\Aecho "::error title=Draft PR::[^"$`\\\n]*"\nexit 1\n\Z')
        checkout = steps[0]
        admission = steps[1]
        self.assertEqual(checkout['with']['ref'], '${{ github.event.pull_request.base.ref }}')
        self.assertIs(checkout['with']['persist-credentials'], False)
        self.assertIn('public-readiness.txt', admission['run'])

    def test_live_snapshot_uses_exact_open_pr_only_with_empty_prefixes(self):
        live = runpy.run_path(str(Path(__file__).with_name('agent-admission-live.py')))
        snapshot = live['snapshot']
        open_prs = snapshot.__globals__['OPEN_PRS']
        with patch.dict(open_prs, {'run': lambda args: (0, json.dumps(pr(7)), '')}):
            self.assertEqual(snapshot('Owner/Repo', 7, ()), [[pr(7)]])
            with self.assertRaises(ValueError):
                snapshot('Owner/Repo', 8, ())
        with patch.dict(open_prs, {'fetch': lambda repo: ([[pr(6), pr(7)]], 'rest')}):
            self.assertEqual(snapshot('Owner/Repo', 7, self.prefixes), [[pr(6), pr(7)]])

    def test_live_snapshot_quota_fallback_rejects_closed_pr(self):
        live = runpy.run_path(str(Path(__file__).with_name('agent-admission-live.py')))
        snapshot = live['snapshot']
        calls = []
        def run(args):
            calls.append(args)
            if args[:2] != ['api', 'graphql']:
                return 1, '', 'API rate limit exceeded'
            node = {'number': 7, 'state': 'CLOSED', 'headRefName': 'agent/fix'}
            return 0, json.dumps({'data': {'repository': {'pullRequest': node}}}), ''
        with patch.dict(snapshot.__globals__['OPEN_PRS'], {'run': run}):
            with self.assertRaisesRegex(ValueError, 'not open'):
                snapshot('Owner/Repo', 7, ())
        self.assertEqual(len(calls), 2)
        self.assertIn('number=7', calls[1])

    def test_empty_queue(self):
        self.assertEqual(admission.admit([[]], self.prefixes, self.limit), (True, 0))

    def test_capacity_boundary(self):
        # Mechanics pinned at the previous limit (3): the policy value is asserted in
        # test_rules_are_the_prefix_authority, not here.
        self.assertEqual(admission.admit([[pr(1), pr(2, 'codex/fix')]], self.prefixes, 3), (True, 2))
        self.assertEqual(admission.admit([[pr(1), pr(2, 'codex/fix'), pr(3)]], self.prefixes, 3), (False, 3))

    def test_pagination_drafts_and_other_branches(self):
        self.assertEqual(admission.admit([[pr(1, draft=True), pr(2, 'codex/fix')],
                                          [pr(3), pr(4, 'fix/human')]], self.prefixes, 3), (False, 3))

    def test_invalid_snapshot_fails_closed(self):
        for pages in (None, {}, [], [None], [[{}]], [[pr(1), pr(1)]],
                      [[{'number': 1, 'state': 'closed', 'head': {'ref': 'agent/x'}}]]):
            with self.subTest(pages=pages), self.assertRaises(ValueError):
                admission.admit(pages, self.prefixes, self.limit)

    def test_rules_are_the_prefix_authority(self):
        # 2026-10-14 (owner decision): the live branch-prefix scope is deliberately empty —
        # no branch counts against the WIP ceiling anymore. The admission mechanics pinned in
        # test_capacity_boundary still hold for whatever scope rules.yaml declares.
        prefixes, limit, cutoff = admission.load_policy()
        self.assertEqual(prefixes, ())
        self.assertEqual(limit, 5)
        self.assertEqual(cutoff, '2026-10-03T20:00:00Z')

    def test_invalid_rules_fail_closed(self):
        import tempfile
        for content in ('{}', '[]', 'autonomous_agent_prs: {}',
                        'autonomous_agent_prs:\n  agent_branch_prefixes: []',
                        'autonomous_agent_prs:\n  agent_branch_prefixes: [agent/]\n  max_open_prs: 0',
                        'autonomous_agent_prs:\n  agent_branch_prefixes: [agent/]\n  max_open_prs: true',
                        'autonomous_agent_prs:\n  agent_branch_prefixes: [agent/]\n  max_open_prs: 3\n  grandfather_created_before: bad'):
            with tempfile.NamedTemporaryFile(mode='w', suffix='.yaml') as rules:
                rules.write(content)
                rules.flush()
                with self.assertRaises(ValueError):
                    admission.load_policy(rules.name)

    def test_caller_cannot_supply_a_future_grandfather_cutoff(self):
        import tempfile
        with tempfile.NamedTemporaryFile(mode='w', suffix='.json') as snapshot:
            json.dump([[pr(1)]], snapshot)
            snapshot.flush()
            result = subprocess.run(
                [sys.executable, str(Path(__file__).with_name('agent-admission.py')),
                 snapshot.name, '--current-pr', '1', '2999-01-01T00:00:00Z'],
                capture_output=True, text=True, check=False,
            )
        self.assertEqual(result.returncode, 1)
        self.assertIn('usage:', result.stderr)

    def test_current_pr_first_three_win_even_with_concurrent_openings(self):
        pages = [[pr(10, draft=True), pr(11, 'codex/fix')], [pr(12), pr(13)]]
        self.assertEqual(admission.admit_current_pr(pages, self.prefixes, 3, 12, self.cutoff), (True, 3))
        self.assertEqual(admission.admit_current_pr(pages, self.prefixes, 3, 13, self.cutoff), (False, 4))

    def test_current_pr_can_proceed_after_an_older_pr_closes(self):
        pages = [[pr(10), pr(11, 'codex/fix'), pr(13)]]
        self.assertEqual(admission.admit_current_pr(pages, self.prefixes, self.limit, 13, self.cutoff), (True, 3))

    def test_grandfathered_pr_does_not_deadlock_the_existing_queue(self):
        pages = [[pr(1, created_at='2026-10-03T18:00:00Z'), pr(2), pr(3), pr(4)]]
        self.assertEqual(admission.admit_current_pr(pages, self.prefixes, self.limit, 1, self.cutoff), (True, 1))
        self.assertEqual(admission.admit_current_pr(pages, self.prefixes, 3, 4, self.cutoff), (False, 4))

    def test_human_branch_is_out_of_scope(self):
        pages = [[pr(1), pr(2), pr(3), pr(4, 'fix/human')]]
        self.assertEqual(admission.admit_current_pr(pages, self.prefixes, self.limit, 4, self.cutoff), (True, 0))

    def test_current_pr_missing_or_timestamp_unreadable_fails_closed(self):
        pages = [[pr(1)]]
        for number, cutoff in ((2, self.cutoff), (1, 'bad')):
            with self.subTest(number=number, cutoff=cutoff), self.assertRaises(ValueError):
                admission.admit_current_pr(pages, self.prefixes, self.limit, number, cutoff)
        with self.assertRaises(ValueError):
            admission.admit_current_pr([[pr(1, created_at=None)]], self.prefixes, self.limit, 1, self.cutoff)


if __name__ == '__main__':
    unittest.main()
