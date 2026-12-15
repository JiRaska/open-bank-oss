#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0

import base64
import copy
import hashlib
import json
from pathlib import Path
import runpy
import tempfile
import unittest
from xml.sax.saxutils import quoteattr

ROOT = Path(__file__).resolve().parents[3]
MODULE = runpy.run_path(str(ROOT / '.github/scripts/transaction-compat-provider-result.py'))
CONSUMER = MODULE['CONSUMER']
ORIGIN = 'https://broker.example.test'
RUNTIME, PROVIDER_SHA, CONTENT = (ch * 40 for ch in 'abc')


class ImmutableResultTest(unittest.TestCase):
    def fixture(self, provider):
        package, verifier = MODULE['REPLAY']['PROVIDER_TESTS'][provider]
        descriptions = [f'Balance fixture {i}' for i in range(5)]
        if provider == 'openbank-ledger-service':
            descriptions = ['POST a balanced two-line CZK journal', 'POST a balanced synthetic two-line CZK journal']
        pact = {'consumer': {'name': CONSUMER}, 'provider': {'name': provider},
                'interactions': [{'description': case} for case in descriptions]}
        content, _ = MODULE['SELECTOR']['canonical_contract'](json.dumps(pact), provider)
        pair = f'{ORIGIN}/pacts/provider/{provider}/consumer/{CONSUMER}'
        immutable = f'{pair}/pact-version/{CONTENT}'
        metadata = base64.urlsafe_b64encode(f'cvn={RUNTIME}'.encode()).decode().rstrip('=')
        envelope = copy.deepcopy(pact)
        envelope['_links'] = {
            'self': {'href': f'{pair}/version/{RUNTIME}'},
            'pb:consumer-version': {'href': f'{ORIGIN}/pacticipants/{CONSUMER}/versions/{RUNTIME}'},
            'pb:pact-version': {'href': immutable},
            'pb:publish-verification-results': {'href': f'{immutable}/metadata/{metadata}/verification-results'},
        }
        receipt = {'consumer': CONSUMER, 'consumer_version': RUNTIME, 'provider': provider,
                   'provider_version': PROVIDER_SHA, 'canonical_pact_sha256': hashlib.sha256(content).hexdigest(),
                   'interaction_count': len(descriptions), 'passed': sorted(descriptions),
                   'broker_publication_performed': False}
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        junit = Path(temp.name) / 'native.xml'
        cases = ''.join(f'<testcase classname="com.openbank.{package}.contract.{verifier}" name={quoteattr(f"{CONSUMER} - {case}")}/>'
                        for case in descriptions)
        junit.write_text(f'<testsuite>{cases}</testsuite>')
        return envelope, content, receipt, junit

    def test_native_result_plan_binds_both_real_native_verifier_classes(self):
        for provider in MODULE['REPLAY']['PROVIDER_TESTS']:
            with self.subTest(provider=provider):
                envelope, content, receipt, junit = self.fixture(provider)
                plan = MODULE['make_plan'](ORIGIN, json.dumps(envelope), content, content, receipt, junit, 123)
                self.assertEqual(plan['pact_version'], CONTENT)
                self.assertEqual(plan['provider_version'], PROVIDER_SHA)
                self.assertEqual(plan['body']['providerApplicationVersion'], PROVIDER_SHA)
                self.assertEqual(plan['body']['buildUrl'], 'https://github.com/JiRaska/open-bank-oss/actions/runs/123')
                self.assertNotIn(ORIGIN, plan['publication_path'])
                self.assertFalse(plan['publication_ready'])

    def test_rejects_mutable_cross_origin_and_wrong_consumer_publication_links(self):
        provider = 'openbank-balance-service'
        envelope, _, _, _ = self.fixture(provider)
        key = 'pb:publish-verification-results'
        original = envelope['_links'][key]['href']
        wrong_metadata = base64.urlsafe_b64encode(('cvn=' + PROVIDER_SHA).encode()).decode().rstrip('=')
        for link in (original.replace(ORIGIN, 'https://other.invalid'), original.replace(f'pact-version/{CONTENT}', f'version/{RUNTIME}'),
                     original.split('/metadata/')[0] + f'/metadata/{wrong_metadata}/verification-results'):
            with self.subTest(link=link):
                envelope['_links'][key]['href'] = link
                with self.assertRaises(ValueError):
                    MODULE['publication_link'](ORIGIN, provider, RUNTIME, json.dumps(envelope))

    def test_rejects_mismatched_immutable_content_and_forged_test_proof(self):
        envelope, content, receipt, junit = self.fixture('openbank-ledger-service')
        other = content.replace(b'balanced two-line', b'different')
        with self.assertRaisesRegex(ValueError, 'differs from the native test snapshot'):
            MODULE['make_plan'](ORIGIN, json.dumps(envelope), other, content, receipt, junit, 123)
        receipt['passed'] = ['different']
        with self.assertRaisesRegex(ValueError, 'differs from the report receipt'):
            MODULE['make_plan'](ORIGIN, json.dumps(envelope), content, content, receipt, junit, 123)


if __name__ == '__main__':
    unittest.main()
