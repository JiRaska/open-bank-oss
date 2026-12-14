#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run the source validator against isolated Git repos with actual test signatures."""

import copy
import hashlib
import json
import runpy
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

VALIDATOR = Path(__file__).resolve().parents[1] / 'validate-transaction-compat-source.py'
_GATELIB = runpy.run_path(str(VALIDATOR.parent / 'gatelib.py'))
hermetic_git_env = _GATELIB['hermetic_git_env']
POLICY = '.github/transaction-worker-compatibility.json'
VERSIONS = 'openbank-libs/gradle/libs.versions.toml'
BUILD = 'openbank-transaction-service/build.gradle.kts'
SOURCE = 'openbank-transaction-service/src/main/kotlin/PaymentActivity.kt'
PAUSED = 'openbank-transaction-service/src/main/resources/db/migration/V29__paused.sql'
PACT_TEST = 'openbank-transaction-service/src/test/kotlin/com/openbank/transaction/contract/BalanceCoverPactConsumerTest.kt'
PACT_JSON = 'pacts/openbank-transaction-service-openbank-balance-service.json'
LEDGER_TEST = 'openbank-transaction-service/src/test/kotlin/com/openbank/transaction/contract/LedgerPostJournalPactConsumerTest.kt'
LEDGER_JSON = 'pacts/openbank-transaction-service-openbank-ledger-service.json'
PACT_PATHS = (PACT_TEST, PACT_JSON, LEDGER_TEST, LEDGER_JSON)


class SourceValidationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.keyring = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.keyring.cleanup)
        cls.env = hermetic_git_env() | {'GNUPGHOME': cls.keyring.name}
        subprocess.run(['gpg', '--batch', '--pinentry-mode', 'loopback', '--passphrase', '',
                        '--quick-generate-key', 'Compatibility Test <test@example.test>',
                        'ed25519', 'sign', '1d'], env=cls.env, capture_output=True, check=True)
        keys = subprocess.check_output(['gpg', '--batch', '--with-colons', '--list-secret-keys'], env=cls.env)
        cls.signer = next(line.split(':')[9] for line in keys.decode().splitlines() if line.startswith('fpr:'))

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name)
        self.git('init', '-q', '-b', 'main')
        self.git('config', 'user.name', 'Compatibility Test')
        self.git('config', 'user.email', 'test@example.test')
        self.git('config', 'user.signingkey', self.signer)
        self.write(BUILD, 'dependencies {\n    implementation("io.temporal:temporal-sdk:1.25.1")\n}\n')
        self.write(SOURCE, 'legacy base\n')
        self.write(PACT_TEST, 'base consumer test\n')
        self.write(PACT_JSON, '{}\n')
        self.write(LEDGER_TEST, 'base ledger consumer test\n')
        self.write(LEDGER_JSON, '{}\n')
        self.legacy_base = self.commit()
        self.write(BUILD, 'dependencies {\n    implementation(libs.temporal.sdk)\n}\n')
        self.write(VERSIONS, '[versions]\ntemporal = "1.40.0"\n[libraries]\n'
                             'temporal-sdk = { module = "io.temporal:temporal-sdk", version.ref = "temporal" }\n')
        self.candidate_base = self.commit()
        self.legacy = self.source(self.legacy_base)
        self.candidate = self.source(self.candidate_base)
        self.policy = dict(legacy=self.legacy, candidate=self.candidate)

    def git(self, *args):
        return subprocess.check_output(['git', *args], cwd=self.repo, env=self.env, stderr=subprocess.PIPE).decode().strip()

    def write(self, name, data):
        path = self.repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(data)
        self.git('add', '--', name)

    def commit(self, sign=False):
        self.git('commit', '-q', '-S' if sign else '--no-gpg-sign', '-m', 'fixture change')
        return self.git('rev-parse', 'HEAD')

    def source(self, base, *, sign=True, path=SOURCE):
        self.git('checkout', '--detach', base)
        self.write(path, 'test change\n')
        return self.entry(base, [self.commit(sign)], [path])

    def entry(self, base, commits, paths):
        return dict(base=base, commits=commits, tree=self.git('rev-parse', f'{commits[-1]}^{{tree}}'),
                    paths=paths, signer=self.signer)

    def control(self, policy=None, raw=None):
        self.git('checkout', 'main')
        self.write(POLICY, raw if raw is not None else json.dumps(self.policy if policy is None else policy))
        return self.commit()

    def invoke(self, lane, control, *flags):
        return subprocess.run([sys.executable, str(VALIDATOR), '--lane', lane, '--control', control, *flags],
                              cwd=self.repo, env=self.env, capture_output=True, text=True, check=False)

    def reject(self, reason, *, policy=None, raw=None, lane='legacy'):
        result = self.invoke(lane, self.control(policy, raw))
        self.assertEqual(result.returncode, 1, result)
        self.assertEqual(result.stdout, '')
        self.assertIn(reason, result.stderr)

    def pact(self, *, lane='legacy', parent=None, sign=True, paths=PACT_PATHS):
        parent = self.policy[lane]['commits'][-1] if parent is None else parent
        self.git('checkout', '--detach', parent)
        for path in paths:
            self.write(path, 'updated consumer evidence\n')
        commit = self.commit(sign)
        self.policy[lane]['pact'] = dict(commit=commit, tree=self.git('rev-parse', f'{commit}^{{tree}}'), signer=self.signer)
        return commit

    def publication_pact(self, *, provider='openbank-balance-service'):
        self.pact()
        self.write(PACT_JSON, json.dumps({
            'consumer': {'name': 'openbank-transaction-service'}, 'provider': {'name': provider},
        }))
        self.git('commit', '-q', '--amend', '-S', '--no-edit')
        commit = self.git('rev-parse', 'HEAD')
        self.legacy['pact'].update(commit=commit, tree=self.git('rev-parse', f'{commit}^{{tree}}'))
        generated = self.repo / 'generated.json'
        generated.write_bytes((self.repo / PACT_JSON).read_bytes())
        return generated

    def test_preflight_validates_material_but_cannot_authorize_publication(self):
        generated = self.publication_pact()
        result = self.invoke('legacy', self.control(), '--publication-preflight', str(generated))
        self.assertEqual(result.returncode, 3, result.stderr)
        receipt = json.loads(result.stdout)
        self.assertEqual(receipt['pact']['sha256'], hashlib.sha256(generated.read_bytes()).hexdigest())
        self.assertIs(receipt['publication']['ready'], False)
        self.assertEqual(receipt['source'], self.legacy['commits'][-1])

    def test_preflight_rejects_different_generated_bytes(self):
        generated = self.publication_pact()
        generated.write_bytes(generated.read_bytes() + b'\n')
        result = self.invoke('legacy', self.control(), '--publication-preflight', str(generated))
        self.assertEqual(result.returncode, 1)
        self.assertIn('generated Pact bytes differ', result.stderr)
        self.assertEqual(result.stdout, '')

    def test_preflight_rejects_pact_for_other_provider(self):
        generated = self.publication_pact(provider='provider-unknown')
        result = self.invoke('legacy', self.control(), '--publication-preflight', str(generated))
        self.assertEqual(result.returncode, 1)
        self.assertIn('unexpected Balance Pact participants', result.stderr)

    def test_exact_pact_receipt_preserves_runtime_identity(self):
        pact = self.pact()
        control = self.control()
        result = self.invoke('legacy', control, '--require-pact-companion')
        self.assertEqual(result.returncode, 0, result.stderr)
        receipt = json.loads(result.stdout)
        self.assertEqual(receipt['source'], self.legacy['commits'][-1])
        self.assertEqual(receipt['tree'], self.legacy['tree'])
        self.assertEqual(receipt['pact'], {
            'commit': pact, 'tree': self.policy['legacy']['pact']['tree'], 'runtime_parent': receipt['source'],
        })

    def test_required_pact_companion_cannot_be_omitted(self):
        result = self.invoke('legacy', self.control(), '--require-pact-companion')
        self.assertEqual(result.returncode, 1)
        self.assertIn('policy has no Pact companion', result.stderr)

    def test_pact_rejects_wrong_runtime_parent(self):
        self.pact(parent=self.candidate['commits'][-1])
        self.reject('not a single direct child of the validated worker source')

    def test_pact_rejects_wrong_tree(self):
        self.pact()
        self.policy['legacy']['pact']['tree'] = self.legacy['tree']
        self.reject('Pact companion tree does not match policy')

    def test_pact_rejects_unsigned_commit(self):
        self.pact(sign=False)
        self.reject('verify-commit failed')

    def test_pact_rejects_unpinned_signer(self):
        self.pact()
        self.policy['legacy']['pact']['signer'] = 'A' * 40
        self.reject('commit signer does not match policy')

    def test_pact_rejects_extra_runtime_change(self):
        self.pact(paths=(*PACT_PATHS, SOURCE))
        self.reject('must change exactly the approved test and Pact files')

    def test_pact_rejects_missing_path(self):
        self.pact(paths=(PACT_TEST, PACT_JSON, LEDGER_TEST))
        self.reject('must change exactly the approved test and Pact files')

    def test_exact_signed_lanes(self):
        control = self.control()
        for lane, entry in self.policy.items():
            with self.subTest(lane=lane):
                result = self.invoke(lane, control)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(json.loads(result.stdout)['source'], entry['commits'][-1])
                self.assertEqual(json.loads(result.stdout)['tree'], entry['tree'])
                self.assertEqual(self.git('rev-parse', 'HEAD'), control)

    def test_rejects_symbolic_control_ref(self):
        self.control()
        result = self.invoke('legacy', 'main')
        self.assertEqual(result.returncode, 1)
        self.assertIn('full lowercase commit SHA', result.stderr)

    def test_rejects_duplicate_policy_key(self):
        self.reject('duplicate policy key', raw='{"legacy":{},"legacy":{},"candidate":{}}')

    def test_rejects_wrong_pinned_tree(self):
        self.policy['legacy']['tree'] = self.candidate['tree']
        self.reject('source tree does not match policy')

    def test_rejects_unsigned_commit(self):
        self.policy['legacy'] = self.source(self.legacy_base, sign=False)
        self.reject('verify-commit failed')

    def test_rejects_unpinned_signer(self):
        self.policy['legacy']['signer'] = 'A' * 40
        self.reject('commit signer does not match policy')

    def test_rejects_unpinned_changed_path(self):
        self.policy['legacy']['paths'] = [SOURCE.replace('Activity', 'Workflow')]
        self.reject('complete history path set differs')

    def test_rejects_forbidden_workflow_pin(self):
        self.policy['legacy'] = self.source(self.legacy_base, path='.github/workflows/release.yml')
        self.reject('forbidden policy path')

    def test_rejects_wrong_sdk_lane(self):
        self.policy['legacy'] = copy.deepcopy(self.candidate)
        self.reject('Temporal SDK does not match lane')

    def test_rejects_base_outside_control_ancestry(self):
        outsider = self.source(self.legacy_base)
        self.policy['legacy'] = self.source(outsider['commits'][0], path=SOURCE.replace('Activity', 'Cover'))
        self.reject('merge-base failed')

    def test_rejects_skipped_ancestor(self):
        first = self.source(self.legacy_base)
        self.policy['legacy'] = self.source(first['commits'][0], path=SOURCE.replace('Activity', 'Cover'))
        self.policy['legacy']['base'] = self.legacy_base
        self.reject('not the next single-parent revision')

    def test_rejects_symlink_in_allowed_path(self):
        self.git('checkout', '--detach', self.legacy_base)
        (self.repo / SOURCE).unlink()
        (self.repo / SOURCE).symlink_to('/dev/null')
        self.git('add', '--', SOURCE)
        self.policy['legacy'] = self.entry(self.legacy_base, [self.commit(True)], [SOURCE])
        self.reject('nonregular file')

    def test_rejects_paused_migration_in_existing_base(self):
        self.git('checkout', 'main')
        self.write(PAUSED, 'SELECT 1;\n')
        base = self.commit()
        self.policy['candidate'] = self.source(base)
        self.reject('includes the paused V29 migration', lane='candidate')


if __name__ == '__main__':
    unittest.main()
