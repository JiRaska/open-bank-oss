#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0

import json
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch

import yaml

ROOT = Path(__file__).resolve().parents[3]
TOOLS = ROOT / '.github/scripts'
WORKFLOW_PATH = ROOT / '.github/workflows/transaction-worker-compatibility.yml'
MODULE = runpy.run_path(str(TOOLS / 'transaction-compat-hosted-handoff.py'))
GLOBALS = MODULE['compare_generated'].__globals__
LEGACY, CANDIDATE, CONTROL = (c * 40 for c in 'abc')
WORKER_SERVICE = MODULE['MODULE']


class HandoffTest(unittest.TestCase):
    def setUp(self):
        fixture = tempfile.TemporaryDirectory()
        self.addCleanup(fixture.cleanup)
        self.path = Path(fixture.name)
        self.source = self.path / 'source'
        self.out = self.path / 'out'
        self.receipt = {'control': CONTROL, 'source': LEGACY, 'pact': {'commit': CANDIDATE}}
        self.git_calls = []
        self.fetched = CANDIDATE
        self.origin = 'https://github.com/JiRaska/open-bank-oss.git'
        reports = self.source / WORKER_SERVICE / 'build/test-results/test'
        reports.mkdir(parents=True)
        pacts = self.source / 'pacts'
        pacts.mkdir()
        for provider, (test, count) in MODULE['PACT_FILES'].items():
            (pacts / f'{WORKER_SERVICE}-{provider}.json').write_text(provider)
            cases = ''.join(f'<testcase name="case {index}"/>' for index in range(count))
            (reports / f'TEST-com.openbank.transaction.contract.{test}.xml').write_text(f'<testsuite>{cases}</testsuite>')

    def git(self, *args):
        self.git_calls.append(args)
        if args[:2] == ('remote', 'get-url'):
            return self.origin.encode()
        if args[0] == 'fetch':
            return b''
        if args[0] == 'rev-parse':
            return self.fetched.encode()
        if args[0] == '-C':
            return CANDIDATE.encode()
        self.assertEqual(args[0], 'show')
        commit, path = args[1].split(':', 1)
        provider = path.removeprefix(f'pacts/{WORKER_SERVICE}-').removesuffix('.json')
        self.assertEqual(commit, CANDIDATE)
        return provider.encode()

    def test_fixed_ref_binds_both_lanes_to_exact_companion(self):
        for lane in ('legacy', 'candidate'):
            with self.subTest(lane=lane):
                self.assertEqual(MODULE['fixed_ref'](lane, CANDIDATE), f'refs/tags/adr-0355-compat-{lane}-bbbbbbbbbbbb')
        with self.assertRaises(ValueError):
            MODULE['fixed_ref']('refs/heads/other', CANDIDATE)

    def test_fixed_remote_fetch_rejects_moved_tag_and_unknown_remote(self):
        with patch.dict(GLOBALS, {'git': self.git, 'validate_policy': lambda *_: {'pact': {'commit': CANDIDATE}}}):
            MODULE['obtain_source'](CONTROL, 'legacy')
            self.assertIn(('fetch', '--no-tags', '--no-write-fetch-head', 'origin',
                           'refs/tags/adr-0355-compat-legacy-bbbbbbbbbbbb:refs/transaction-compatibility/handoff/legacy'),
                          self.git_calls)
            self.fetched = LEGACY
            with self.assertRaisesRegex(ValueError, 'fetched tag target does not match'):
                MODULE['obtain_source'](CONTROL, 'legacy')
            self.git_calls.clear()
            self.origin = 'https://unknown.example.test/other'
            with self.assertRaisesRegex(ValueError, 'not from the fixed repository'):
                MODULE['obtain_source'](CONTROL, 'legacy')
            self.assertEqual(self.git_calls, [('remote', 'get-url', 'origin')])

    def test_control_rejects_non_main_or_other_workflow_before_git(self):
        env = dict(GITHUB_EVENT_NAME='workflow_dispatch', GITHUB_REF='refs/heads/main',
                   GITHUB_REPOSITORY=MODULE['REPO'], GITHUB_WORKFLOW_REF=MODULE['WORKFLOW'],
                   GITHUB_SHA=CONTROL, GITHUB_WORKFLOW_SHA=CONTROL)
        with patch.dict(GLOBALS, {'git': self.git}):
            for key in ('GITHUB_REF', 'GITHUB_WORKFLOW_REF', 'GITHUB_EVENT_NAME', 'GITHUB_WORKFLOW_SHA'):
                with self.subTest(key=key), patch.dict(env, {key: 'invalid'}):
                    with self.assertRaises(ValueError):
                        MODULE['control_identity'](env)
            self.assertEqual(self.git_calls, [])

    def test_two_contract_handoff_stays_blocked_for_publication(self):
        with patch.dict(GLOBALS, {'git': self.git}):
            MODULE['compare_generated'](self.receipt, self.source, self.out)
        evidence = json.loads((self.out / 'handoff.json').read_text())
        self.assertEqual(evidence['source'], LEGACY)
        self.assertEqual(evidence['pact']['commit'], CANDIDATE)
        self.assertEqual(evidence['contracts']['openbank-balance-service']['interactions'], 5)
        self.assertEqual(evidence['contracts']['openbank-ledger-service']['interactions'], 2)
        self.assertIs(evidence['publication_ready'], False)
        self.assertIs(evidence['deployment_performed'], False)

    def test_missing_or_different_contract_emits_no_handoff(self):
        changed = self.source / 'pacts' / f'{WORKER_SERVICE}-openbank-balance-service.json'
        changed.write_text('different')
        with patch.dict(GLOBALS, {'git': self.git}):
            with self.assertRaisesRegex(ValueError, 'differs from signed evidence'):
                MODULE['compare_generated'](self.receipt, self.source, self.out)
        self.assertFalse((self.out / 'handoff.json').exists())

    def test_skipped_test_emits_no_handoff(self):
        report = next((self.source / WORKER_SERVICE / 'build/test-results/test').glob('*Ledger*'))
        report.write_text('<testsuite><testcase name="ordinary"/><testcase name="synthetic"><skipped/></testcase></testsuite>')
        with patch.dict(GLOBALS, {'git': self.git}):
            with self.assertRaisesRegex(ValueError, 'Pact tests did not all succeed'):
                MODULE['compare_generated'](self.receipt, self.source, self.out)
        self.assertFalse((self.out / 'handoff.json').exists())

    def test_workflow_shape_has_only_read_permission_and_fixed_lanes(self):
        text = WORKFLOW_PATH.read_text()
        workflow = yaml.safe_load(text)
        self.assertEqual(workflow['permissions'], {'contents': 'read'})
        self.assertEqual(workflow.get('on', workflow.get(True)), {'workflow_dispatch': None})
        job = workflow['jobs']['pact-handoff']
        self.assertEqual(job['strategy']['matrix'], {'lane': ['legacy', 'candidate']})
        self.assertIn("github.ref == 'refs/heads/main'", job['if'])
        self.assertNotIn('environment', job)
        for forbidden in ('secrets.', 'id-token:', 'pull-requests:', 'configure-aws-credentials', 'deploy signal'):
            self.assertNotIn(forbidden, text)
        policy, checkout = job['steps'][:2]
        self.assertTrue(policy['uses'].startswith('step-security/harden-runner@'))
        self.assertEqual(policy['with']['egress-policy'], 'block')
        self.assertTrue(checkout['uses'].startswith('actions/checkout@'))
        self.assertFalse(checkout['with']['persist-credentials'])


if __name__ == '__main__':
    unittest.main()
