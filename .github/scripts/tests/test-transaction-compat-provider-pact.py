#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0

import hashlib
import json
import tempfile
from pathlib import Path
import runpy
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / 'transaction-compat-provider-pact.py'
MODULE = runpy.run_path(str(SCRIPT))
GLOBALS = MODULE['preflight'].__globals__
CONTROL, RUNTIME, COMPANION, BALANCE, LEDGER = (c * 40 for c in 'abcde')
BALANCE_SERVICE = 'openbank-balance-service'
LEDGER_SERVICE = 'openbank-ledger-service'
CONSUMER = 'openbank-transaction-service'
POLICY = MODULE['POLICY']


class CompatibilityPactTest(unittest.TestCase):
    def setUp(self):
        self.env = dict(GITHUB_EVENT_NAME='workflow_dispatch', GITHUB_REF='refs/heads/main',
                        GITHUB_WORKFLOW_REF=MODULE['WORKFLOW'], GITHUB_SHA=CONTROL, GITHUB_WORKFLOW_SHA=CONTROL,
                        PACT_BROKER_URL='https://broker.example.test')
        self.provider = BALANCE_SERVICE
        self.head = BALANCE
        self.pins = {BALANCE_SERVICE: BALANCE, LEDGER_SERVICE: LEDGER}
        self.pact = dict(consumer={'name': CONSUMER}, provider={'name': self.provider},
                         interactions=[{'description': f'Balance case {index}'} for index in range(5)])
        self.broker_pact = self.pact | {'_links': {'self': {'href': 'https://broker.example.test'}}}
        self.calls = []
        self.git_calls = []
        self.dirty = b''

    def git(self, *args):
        self.git_calls.append(args)
        if args == ('show', f'{CONTROL}:{MODULE["ORIGIN_POLICY"]}'):
            return hashlib.sha256(b'https://broker.example.test').hexdigest().encode()
        if args == ('show', f'{CONTROL}:{POLICY}'):
            return json.dumps(self.pins).encode()
        if args[0] == 'merge-base':
            self.assertEqual(args, ('merge-base', '--is-ancestor', self.pins[self.provider], CONTROL))
            return b''
        if args[0] == '-C' and args[2] == 'status':
            return self.dirty
        if args[0] == '-C' and args[2] == 'rev-parse':
            return self.head.encode()
        self.assertEqual(args, ('show', f'{COMPANION}:pacts/{CONSUMER}-{self.provider}.json'))
        return json.dumps(self.pact).encode()

    def fetch(self, url, env):
        self.calls.append(url)
        return json.dumps(self.broker_pact).encode()

    def run_preflight(self):
        with patch.dict(GLOBALS, {'git': self.git, 'validate_source': lambda *a, **k: {
            'source': RUNTIME, 'control': CONTROL, 'pact': {'commit': COMPANION},
        }}):
            return MODULE['preflight'](self.env, 'candidate', self.provider, Path('/fixture'), fetch=self.fetch)

    def test_exact_balance_version_uses_runtime_sha_and_companion_content(self):
        data, receipt = self.run_preflight()
        self.assertTrue(self.calls[0].endswith(f'/provider/{BALANCE_SERVICE}/consumer/{CONSUMER}/version/{RUNTIME}'))
        self.assertEqual(receipt['provider_version'], BALANCE)
        self.assertEqual(receipt['consumer_version'], RUNTIME)
        self.assertEqual(receipt['pact_companion'], COMPANION)
        self.assertEqual(receipt['interaction_count'], 5)
        with tempfile.TemporaryDirectory() as directory:
            path = MODULE['save_snapshot'](data, directory)
            self.assertEqual(path.read_bytes(), data)
            self.assertEqual(path.stat().st_mode & 0o777, 0o400)
            self.assertNotIn('_links', json.loads(data))

    def test_ledger_uses_companion_pact_and_exact_ledger_version(self):
        self.provider, self.head = LEDGER_SERVICE, LEDGER
        self.pact['provider']['name'] = self.provider
        self.pact['interactions'][:] = [{'description': 'ordinary journal'}, {'description': 'synthetic journal'}]
        _, receipt = self.run_preflight()
        self.assertEqual(receipt['provider_version'], LEDGER)
        self.assertEqual(receipt['interaction_count'], 2)

    def test_rejects_signed_ledger_pact_missing_interaction_before_fetch(self):
        self.provider, self.head = LEDGER_SERVICE, LEDGER
        self.pact['provider']['name'] = self.provider
        self.pact['interactions'][:] = [{'description': 'ordinary journal'}]
        with self.assertRaisesRegex(ValueError, 'expected interaction count'):
            self.run_preflight()
        self.assertEqual(self.calls, [])

    def test_fails_when_balance_provider_pin_is_pending_review(self):
        self.pins[BALANCE_SERVICE] = None
        with self.assertRaisesRegex(ValueError, 'no reviewed exact version pin'):
            self.run_preflight()
        self.assertEqual(self.calls, [])

    def test_rejects_wrong_provider_checkout(self):
        self.head = LEDGER
        with self.assertRaisesRegex(ValueError, 'does not match the reviewed provider pin'):
            self.run_preflight()
        self.assertEqual(self.calls, [])

    def test_rejects_dirty_provider_checkout(self):
        self.dirty = b'?? unreviewed-fixture\n'
        with self.assertRaisesRegex(ValueError, 'provider checkout is not clean'):
            self.run_preflight()
        self.assertEqual(self.calls, [])

    def test_rejects_non_main_or_wrong_workflow(self):
        for key in ('GITHUB_REF', 'GITHUB_WORKFLOW_REF', 'GITHUB_WORKFLOW_SHA'):
            with self.subTest(key=key), patch.dict(self.env, {key: 'invalid'}):
                with self.assertRaises(ValueError):
                    self.run_preflight()
        self.assertEqual(self.git_calls, [])

    def test_rejects_mismatching_broker_content_even_with_matching_participants(self):
        self.broker_pact['interactions'] = [{'description': 'different'}]
        with self.assertRaisesRegex(ValueError, 'differs from the signed source'):
            self.run_preflight()

    def test_rejects_wrong_https_origin_before_fetch(self):
        self.env['PACT_BROKER_URL'] = 'https://other.example.test'
        with self.assertRaisesRegex(ValueError, 'does not match the reviewed pin'):
            self.run_preflight()
        self.assertEqual(self.calls, [])

    def test_rejects_url_credentials_or_redirect(self):
        for value in ('https://name:secret@broker.example.test', 'https://broker.example.test?latest=true', 'http://broker.example.test'):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, 'invalid HTTPS Pact Broker origin'):
                MODULE['exact_url'](value, self.provider, RUNTIME)
        with self.assertRaisesRegex(ValueError, 'redirected'):
            MODULE['NoRedirect']().redirect_request(None, None, 302, 'redirect', None, 'https://other.example.test')


if __name__ == '__main__':
    unittest.main()
