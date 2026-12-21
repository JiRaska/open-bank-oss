#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import base64
import copy
import datetime as dt
import hashlib
import importlib.util
import json
import os
import subprocess
import tempfile
from unittest.mock import patch
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location('policy', Path(__file__).with_name('platform-direct-pin.py'))
policy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(policy)
SOURCE = 'a' * 40
DIGEST = 'sha256:' + 'b' * 64
OLD = 'sha256:' + 'c' * 64
RECEIPT = 'd' * 64
REPO = 'owner/repo'
NOW = dt.datetime(2026, 12, 21, 12, tzinfo=dt.timezone.utc)
ROLLBACK_SCAN = {'report_sha256': 'e' * 64, 'scanned_at': NOW.isoformat(),
                 'db_updated_at': NOW.isoformat(), 'digest': OLD}


def pin(number, digest=DIGEST, receipt=RECEIPT, rollback=False, high=None, attempt=1):
    tag = f'v0.10.2-{SOURCE[:12]}-r{100 + number}-{attempt}-n{number}'
    return {'component': 'pyrra', 'tag': tag, 'digest': digest, 'image_source_sha': SOURCE,
            'rollback': rollback, 'platform': policy.metadata(tag, SOURCE, number, receipt, high, ROLLBACK_SCAN if rollback else None)}


def receipt_envelope(**overrides):
    receipt = {'schemaVersion': 1, 'predicateType': policy.TYPE, 'image': 'openbank-pyrra',
               'imageDigest': DIGEST, 'sourceSha': SOURCE, 'repository': REPO,
               'workflowPath': policy.WORKFLOW, 'platform': 'linux/arm64', 'event': 'workflow_dispatch',
               'runId': 112, 'runNumber': 12, 'attempt': 1, 'recordedAt': NOW.isoformat(),
               'scanner': {'name': 'Trivy', 'VulnerabilityDB': {'UpdatedAt': NOW.isoformat()}}, 'reportSha256': 'e' * 64,
               'gate': {'status': 'passed', 'severity': 'CRITICAL', 'ignoreUnfixed': True, 'ignoreFileSha256': None},
               'counts': {'CRITICAL': {'fixable': 0, 'unfixed': 0}}} | overrides
    raw = (json.dumps(receipt, sort_keys=True, separators=(',', ':')) + '\n').encode()
    statement = {'predicateType': policy.TYPE, 'subject': [{'digest': {'sha256': DIGEST[7:]}}], 'predicate': receipt}
    envelope = {'payload': base64.b64encode(json.dumps(statement).encode()).decode()}
    return [envelope], hashlib.sha256(raw).hexdigest()


class BranchContractTest(unittest.TestCase):
    def test_seed_direct_rollback_and_stale_generation_through_real_git_contract(self):
        checker_path = Path(__file__).with_name('check-deploy-pin-branch.py')
        spec = importlib.util.spec_from_file_location('pin_checker', checker_path)
        checker = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(checker)
        clean_env = {key: value for key, value in os.environ.items() if not key.startswith('GIT_')}
        with tempfile.TemporaryDirectory() as name, patch.dict(os.environ, clean_env, clear=True):
            root = Path(name)
            def git(*args):
                return subprocess.check_output(['git', '-C', name, '-c', 'user.email=fixture@example.com',
                                                '-c', 'user.name=Fixture', '-c', 'commit.gpgsign=false',
                                                '-c', 'core.hooksPath=/dev/null', *args], text=True).strip()
            def write(path, text):
                target = root / path; target.parent.mkdir(parents=True, exist_ok=True); target.write_text(text)
            def commit(message):
                git('add', '--all'); git('commit', '-qm', message); return git('rev-parse', 'HEAD')
            git('init', '-q', '-b', 'main')
            write('initial', 'fixture')
            write('openbank-infra/docker/pyrra/Dockerfile', 'ARG PYRRA_VERSION=v0.10.2\n')
            source = commit('reviewed image source')
            source_tag = f'v0.10.2-{source[:12]}-r110-1-n10'
            image = f'{checker.REGISTRY}/openbank-pyrra'
            write('openbank-libs/governance/rules.yaml', (checker_path.parents[2] / 'openbank-libs/governance/rules.yaml').read_text())
            config = json.loads(Path(__file__).with_name('platform-direct-pin-policy.json').read_text())
            config['pyrra']['enabled'] = True
            write(policy.POLICY_PATH, json.dumps(config))
            write(f'{checker.COMPONENTS_DIR}/pyrra/deployments.yaml', f"""apiVersion: apps/v1
kind: Deployment
metadata:
  name: pyrra-api
  namespace: observability
spec:
  template:
    spec:
      containers:
        - name: pyrra
          image: {image}:{source_tag}@{OLD}
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: pyrra-kubernetes
  namespace: observability
spec:
  template:
    spec:
      containers:
        - name: pyrra
          image: {image}:{source_tag}@{OLD}
""")
            app = f"""apiVersion: argoproj.io/v1alpha1
kind: Application
metadata:
  name: pyrra-runtime
spec:
  source:
    repoURL: git@github.com:JiRaska/open-bank-oss.git
    targetRevision: main
    path: {checker.COMPONENTS_DIR}/pyrra
  destination:
    server: https://kubernetes.default.svc
    namespace: observability
"""
            write('openbank-infra/gitops/apps/pyrra-runtime.yaml', app)
            deployment_path = f'{checker.COMPONENTS_DIR}/pyrra/deployments.yaml'
            baseline_yaml = (root / deployment_path).read_text()
            write(deployment_path, baseline_yaml.replace(f'image: {image}:{source_tag}@{OLD}',
                                                         f'image: "{image}:{source_tag}@{OLD}"', 1))
            quoted_main = commit('quoted exact seed image')
            self.assertEqual(checker.platform_seed_identity(root, quoted_main, 'pyrra'), (source, source_tag, OLD))
            write(deployment_path, baseline_yaml.replace(f'image: {image}:{source_tag}@{OLD}',
                                                         f'image: {image}:{source_tag}', 1))
            unpinned_main = commit('one unpinned target')
            with self.assertRaisesRegex(checker.PinError, 'every target image'):
                checker.platform_seed_identity(root, unpinned_main, 'pyrra')
            write(deployment_path, baseline_yaml.replace(f'image: {image}:{source_tag}@{OLD}',
                                                         'image: docker.io/library/busybox:1', 1))
            missing_main = commit('one Deployment missing target image')
            with self.assertRaisesRegex(checker.PinError, 'no target image'):
                checker.platform_seed_identity(root, missing_main, 'pyrra')
            write(deployment_path, baseline_yaml)
            seed_main = commit('reviewed dormant migration app')
            write('openbank-infra/gitops/apps/pyrra-runtime.yaml', app.replace('targetRevision: main', 'targetRevision: deploy/sandbox').replace(f'path: {checker.COMPONENTS_DIR}/pyrra', 'path: pins/pyrra') + '  syncPolicy:\n    automated: {}\n')
            active_main = commit('reviewed activation')
            git('checkout', '--orphan', 'deploy/sandbox'); git('rm', '-rf', '.')
            write('README.md', 'protected branch'); parent = commit('root')
            def candidate(manifest, tag, digest, metadata, rollback=False):
                files = checker.render(root, 'pyrra', manifest, source, tag, digest, rollback, metadata)
                for path, data in files.items():
                    target = root / checker.PINS_DIR / 'pyrra' / path
                    target.parent.mkdir(parents=True, exist_ok=True); target.write_bytes(data)
                return commit('pin fixture')
            baseline = policy.metadata(source_tag, source, 10, None)
            seed = candidate(seed_main, source_tag, OLD, baseline)
            self.assertEqual(checker.check_commit(root, seed, parent, seed_main), ['pyrra'])
            new_tag = f'v0.10.2-{source[:12]}-r112-1-n12'
            fresh = policy.metadata(new_tag, source, 12, RECEIPT)
            new = candidate(active_main, new_tag, DIGEST, fresh)
            self.assertEqual(checker.check_commit(root, new, seed, active_main), ['pyrra'])
            git('checkout', '-q', 'main')
            config['pyrra']['enabled'] = False
            write(policy.POLICY_PATH, json.dumps(config))
            disabled_main = commit('disable automatic policy')
            git('checkout', '-q', 'deploy/sandbox')
            with self.assertRaisesRegex(checker.PinError, 'exact current reviewed main'):
                checker.check_commit(root, new, seed, disabled_main)
            self.assertEqual(checker.check_commit(root, new, seed, disabled_main, enforce_current=False), ['pyrra'])
            rolled_back = policy.metadata(source_tag, source, 10, None, [12, 1], ROLLBACK_SCAN)
            rollback = candidate(active_main, source_tag, OLD, rolled_back, True)
            self.assertEqual(checker.check_commit(root, rollback, new, active_main), ['pyrra'])
            stale_tag = f'v0.10.2-{source[:12]}-r111-1-n11'
            stale = candidate(active_main, stale_tag, DIGEST, policy.metadata(stale_tag, source, 11, RECEIPT, [12, 1]))
            with self.assertRaisesRegex(checker.PinError, 'generation moves backwards'):
                checker.check_commit(root, stale, rollback, active_main)


class PlatformPinTest(unittest.TestCase):
    def test_seed_only_retains_reviewed_image(self):
        seeded = pin(10, OLD, None)
        exact = SOURCE, seeded['tag'], OLD
        policy.transition(None, seeded, exact)
        for changed in (pin(10), pin(10, DIGEST, None), pin(10, OLD, None, high=[11, 1])):
            with self.assertRaises(ValueError):
                policy.transition(None, changed, exact)

    def test_promotion_requires_active_reviewed_app_and_receipt(self):
        old = pin(10, OLD, None)
        new = pin(11)
        policy.transition(old, new, active=True)
        with self.assertRaises(ValueError):
            policy.transition(old, new)
        with self.assertRaises(ValueError):
            policy.transition(old, pin(11, receipt=None), active=True)

    def test_generation_is_monotonic_even_after_rollback(self):
        new = pin(12)
        rollback = pin(10, OLD, None, rollback=True, high=[12, 1])
        policy.transition(new, rollback, historical=True, active=True)
        with self.assertRaises(ValueError):
            policy.transition(new, rollback, historical=False, active=True)
        for stale in (pin(11), pin(12)):
            with self.assertRaises(ValueError):
                policy.transition(rollback, stale, active=True)
        policy.transition(rollback, pin(12, attempt=2), active=True)

    def test_repin_cannot_modify_evidence(self):
        old = pin(12)
        policy.transition(old, copy.deepcopy(old))
        changed = copy.deepcopy(old)
        changed['platform']['scan_receipt_sha256'] = 'f' * 64
        with self.assertRaises(ValueError):
            policy.transition(old, changed)

    def test_receipt_identity_and_freshness(self):
        tag = pin(12)['tag']
        envelopes, digest = receipt_envelope()
        self.assertEqual(policy.verify_receipt(envelopes, 'pyrra', SOURCE, tag, DIGEST, digest, REPO, NOW), 12)
        variants = [dict(sourceSha='f' * 40), dict(imageDigest=OLD), dict(runNumber=11), dict(repository='other/repo'),
                    dict(recordedAt=(NOW - dt.timedelta(hours=3)).isoformat()), dict(platform='linux/amd64'),
                    dict(scanner={'name':'Trivy','VulnerabilityDB':{'UpdatedAt':(NOW - dt.timedelta(days=2)).isoformat()}}),
                    dict(counts={'CRITICAL': {'fixable': 1}}), dict(gate={'status': 'passed', 'severity': 'CRITICAL',
                         'ignoreUnfixed': True, 'ignoreFileSha256': 'f' * 64})]
        for override in variants:
            envelopes, digest = receipt_envelope(**override)
            with self.subTest(override=override), self.assertRaises(ValueError):
                policy.verify_receipt(envelopes, 'pyrra', SOURCE, tag, DIGEST, digest, REPO, NOW)
        envelopes, _ = receipt_envelope()
        with self.assertRaises(ValueError):
            policy.verify_receipt(envelopes, 'pyrra', SOURCE, tag, DIGEST, 'f' * 64, REPO, NOW)

    def test_rollback_fresh_scan_reports_exact_digest_and_database(self):
        ref = 'registry.example/openbank-pyrra@' + OLD
        report = {'ArtifactType': 'container_image', 'ArtifactName': ref, 'CreatedAt': NOW.isoformat(),
                  'Results': [{'Vulnerabilities': []}]}
        scanner = {'VulnerabilityDB': {'UpdatedAt': NOW.isoformat()}}
        raw = json.dumps(report).encode()
        receipt = policy.rollback_scan_metadata(raw, scanner, ref, NOW)
        self.assertEqual(receipt['digest'], OLD)
        self.assertEqual(receipt['report_sha256'], hashlib.sha256(raw).hexdigest())
        with self.assertRaises(ValueError):
            policy.rollback_scan_metadata(raw, scanner, ref.replace(OLD, DIGEST), NOW)
        report['Results'][0]['Vulnerabilities'] = [{'Severity': 'CRITICAL', 'FixedVersion': '1.2.3'}]
        with self.assertRaises(ValueError):
            policy.rollback_scan_metadata(json.dumps(report).encode(), scanner, ref, NOW)

    def test_unapproved_upstream_version(self):
        new = pin(12)
        new['tag'] = new['tag'].replace('v0.10.2', 'v0.11.0')
        with self.assertRaises(ValueError):
            policy.transition(pin(10, OLD), new, active=True)


if __name__ == '__main__':
    unittest.main()
