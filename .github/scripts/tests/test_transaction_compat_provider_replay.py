#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0

import hashlib
import json
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch
from xml.sax.saxutils import quoteattr

ROOT = Path(__file__).resolve().parents[3]
MODULE = runpy.run_path(str(ROOT / '.github/scripts/transaction-compat-provider-replay.py'))
GLOBALS = MODULE['load_snapshot'].__globals__
CONSUMER = MODULE['CONSUMER']
BALANCE = 'openbank-balance-service'
LEDGER = 'openbank-ledger-service'
CONTROL, WORKER, PACT, PROVIDER = (c * 40 for c in 'abcd')


class ProviderReplayTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        self.snapshot = self.directory / 'snapshot.json'
        self.report = self.directory / 'test.xml'
        self.source = {'source': WORKER, 'pact': {'commit': PACT}}

    def pact(self, provider):
        cases = [f'Balance fixture {i}' for i in range(5)]
        if provider == LEDGER:
            cases = ['POST a balanced two-line CZK journal', 'POST a balanced synthetic two-line CZK journal']
        doc = {'consumer': {'name': CONSUMER}, 'provider': {'name': provider},
               'interactions': [{'description': case} for case in cases]}
        return MODULE['SELECTOR']['canonical_contract'](json.dumps(doc), provider)[0], cases

    def write_report(self, provider, cases, skipped=False):
        package, name = MODULE['PROVIDER_TESTS'][provider]
        classname = quoteattr(f'com.openbank.{package}.contract.{name}')
        tests = []
        for case in cases:
            title = quoteattr(f'{CONSUMER} - {case}')
            skipped_element = '<skipped/>' if skipped else ''
            tests.append(f'<testcase classname={classname} name={title}>{skipped_element}</testcase>')
        self.report.write_text('<testsuite>' + ''.join(tests) + '</testsuite>')

    def test_exact_native_file_pact_reports_for_both_real_class_names(self):
        for provider in (BALANCE, LEDGER):
            with self.subTest(provider=provider):
                pact, cases = self.pact(provider)
                self.write_report(provider, cases)
                self.assertEqual(MODULE['verify_report'](self.report, provider, pact), sorted(cases))

    def test_refuses_missing_failed_or_wrong_interaction(self):
        pact, cases = self.pact(BALANCE)
        for report_cases, skipped in ((cases[:1], False), (cases, True), (['different', cases[1]], False)):
            self.write_report(BALANCE, report_cases, skipped)
            with self.assertRaises(ValueError):
                MODULE['verify_report'](self.report, BALANCE, pact)

    def test_refuses_wrong_provider_class_even_with_exact_consumer_cases(self):
        pact, cases = self.pact(LEDGER)
        self.write_report(BALANCE, cases)
        with self.assertRaisesRegex(ValueError, 'incomplete or failed'):
            MODULE['verify_report'](self.report, LEDGER, pact)

    def test_snapshot_requires_exact_signed_content_and_consumer_provider_receipt(self):
        pact, cases = self.pact(BALANCE)
        self.snapshot.write_bytes(pact)
        receipt = {'consumer': CONSUMER, 'consumer_version': WORKER, 'provider': BALANCE,
                   'provider_version': PROVIDER, 'pact_companion': PACT,
                   'canonical_pact_sha256': hashlib.sha256(pact).hexdigest(), 'interaction_count': len(cases)}
        with patch.dict(GLOBALS, {'expected_snapshot': lambda *_: (self.source, PROVIDER, pact, len(cases))}):
            self.assertEqual(MODULE['load_snapshot'](self.snapshot, receipt, CONTROL, 'legacy', BALANCE), pact)
            with self.assertRaisesRegex(ValueError, 'exact consumer and provider versions'):
                MODULE['load_snapshot'](self.snapshot, receipt | {'provider_version': CONTROL}, CONTROL, 'legacy', BALANCE)
            self.snapshot.write_bytes(pact.replace(b'Balance fixture 0', b'different'))
            with self.assertRaisesRegex(ValueError, 'differs from the signed consumer Pact'):
                MODULE['load_snapshot'](self.snapshot, receipt, CONTROL, 'legacy', BALANCE)

    def test_replay_does_not_inherit_secret_or_worker_environment(self):
        env = MODULE['replay_environment']({
            'PATH': '/usr/bin', 'JAVA_HOME': '/java', 'PACT_BROKER_PASSWORD': 'secret', 'PACT_BROKER_URL': 'url',
            'AWS_SECRET_ACCESS_KEY': 'secret', 'GH_TOKEN': 'secret', 'GITHUB_TOKEN': 'secret', 'GRADLE_OPTS': 'injected',
        }, self.directory / 'gradle')
        self.assertEqual(set(env), {'PATH', 'JAVA_HOME', 'GRADLE_USER_HOME'})

    def test_balance_provider_uses_native_folder_loader(self):
        package, test = MODULE['PROVIDER_TESTS'][BALANCE]
        verifier = ROOT / BALANCE / f'src/test/kotlin/com/openbank/{package}/contract/{test}.kt'
        text = verifier.read_text()
        self.assertIn('@PactFolder("../pacts")', text)
        self.assertIn(f'@Provider("{BALANCE}")', text)
        self.assertIn('verifyInteraction()', text)

    def test_ledger_launch_uses_dedicated_task_and_exact_snapshot(self):
        pact, cases = self.pact(LEDGER)
        self.write_report(LEDGER, cases)
        package, test = MODULE['PROVIDER_TESTS'][LEDGER]

        def fixture_git(*args):
            if args[0] == 'rev-parse':
                return str(ROOT).encode()
            if args[0] == 'clone':
                checkout = Path(args[-1])
                verifier = checkout / LEDGER / f'src/test/kotlin/com/openbank/{package}/contract/{test}.kt'
                verifier.parent.mkdir(parents=True)
                verifier.write_text('@PactSource(TransactionSyntheticSnapshotLoader::class)')
            return b''

        def run(args, *, cwd, env, check):
            self.assertTrue(check)
            self.assertNotIn('PACT_BROKER_PASSWORD', env)
            self.assertIn(f':{LEDGER}:transactionSyntheticProviderPactTest', args)
            self.assertIn('-Dpact.verifier.publishResults=false', args)
            self.assertIn(f'-Dtransaction.synthetic.pact.sha256={hashlib.sha256(pact).hexdigest()}', args)
            snapshot = Path(next(arg.split('=', 1)[1] for arg in args
                                 if arg.startswith('-Dtransaction.synthetic.pact.file=')))
            self.assertEqual(snapshot.read_bytes(), pact)
            self.assertEqual(snapshot.stat().st_mode & 0o777, 0o400)
            junit = cwd / LEDGER / 'build/test-results/transactionSyntheticProviderPactTest'
            junit.mkdir(parents=True)
            (junit / f'TEST-com.openbank.{package}.contract.{test}.xml').write_bytes(self.report.read_bytes())

        with patch.dict(GLOBALS, {'git': fixture_git}), patch.object(MODULE['subprocess'], 'run', run):
            self.assertEqual(MODULE['native_replay'](LEDGER, PROVIDER, pact, self.directory), sorted(cases))
        self.assertTrue((self.directory / 'native-provider-junit.xml').is_file())


if __name__ == '__main__':
    unittest.main()
