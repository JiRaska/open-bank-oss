#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Execute the real DR shell step against isolated fake Kubernetes/HTTP boundaries.

This verifies orchestration and cleanup only; it is not evidence of a database restore.
"""
import base64
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = ROOT / '.github/workflows/dr-restore-verify.yml'
KUBECTL = r'''
import json, os, pathlib, signal, sys, time
root = pathlib.Path(os.environ['DR_TEST_STATE'])
args = sys.argv[1:]
with (root / 'calls').open('a') as log:
    log.write(json.dumps(args) + '\n')
if len(args) > 4 and args[2:5] == ['create', 'configmap', 'ledger-dr-check-auth']:
    public_file = pathlib.Path(next(a.split('=', 2)[2] for a in args if a.startswith('--from-file=public-key=')))
    properties = pathlib.Path(next(a.split('=', 2)[2] for a in args if a.startswith('--from-file=dr-check.properties=')))
    assert properties.is_file()
    assert public_file.name == 'public-key'
    assert 'PRIVATE' not in public_file.read_text() and 'Bearer' not in public_file.read_text()
    (root / 'auth-directory').write_text(str(public_file.parent))
    sys.exit(0)
if args[:2] == ['create', 'namespace']:
    if os.environ['DR_TEST_CASE'] == 'collision':
        sys.exit(1)
    if os.environ['DR_TEST_CASE'] != 'policy-failure':
        (root / 'resources').write_text(json.dumps([['networkpolicy', 'ledger-dr-check-isolation']]))
    sys.exit(0)
if len(args) > 3 and args[2:4] == ['get', 'networkpolicy']:
    sys.exit(1 if os.environ['DR_TEST_CASE'] == 'policy-failure' else 0)
if args[:2] == ['delete', 'namespace'] and os.environ['DR_TEST_CASE'] == 'delete-failure':
    sys.exit(1)
if args[:2] == ['get', 'rollout']:
    if os.environ['DR_TEST_CASE'] == 'unqualified-image':
        print('registry.invalid/ledger:fixture')
    elif os.environ['DR_TEST_CASE'] == 'malformed-image-reference':
        print('registry.invalid/ledger#bad@sha256:' + 'a' * 64)
    else:
        print('registry.invalid/ledger:fixture@sha256:' + 'a' * 64)
elif len(args) > 3 and args[2:4] == ['get', 'pods']:
    case = os.environ['DR_TEST_CASE']
    image_id = ('containerd://sha256:' + 'c' * 64
                if case == 'runtime-config-digest' else
                'docker-pullable://registry.invalid/other-ledger@sha256:' + 'c' * 64
                if case == 'runtime-repository-mismatch' else
                'docker-pullable://registry.invalid/ledger@sha256:' + 'b' * 64)
    pod = {
        'metadata': {'name': 'ledger-service-dr-check-abc123', 'namespace': 'dr-verify-987654-2',
                     'uid': 'fixture-pod-uid',
                     'labels': {'app.kubernetes.io/name': 'ledger-service-dr-check'},
                     'ownerReferences': [{'kind': 'ReplicaSet', 'name': 'ledger-service-dr-check-abc123',
                                          'uid': 'fixture-rs', 'controller': True}]},
        'spec': {'containers': [{'name': 'ledger-service',
                                 'image': 'registry.invalid/ledger:fixture@sha256:' + 'a' * 64}]},
        'status': {'conditions': [{'type': 'Ready', 'status': 'True'}],
                   'containerStatuses': [{'name': 'ledger-service', 'ready': True,
                                          'containerID': 'containerd://fixture-container-id', 'image': image_id,
                                          'imageID': image_id}]},
    }
    if case == 'ambiguous-ready-pods':
        duplicate = json.loads(json.dumps(pod))
        duplicate['metadata']['name'] += '-duplicate'
        print(json.dumps({'items': [pod, duplicate]}))
    else:
        print(json.dumps({'items': [pod]}))
elif len(args) > 3 and args[2:4] == ['get', 'pod']:
    case = os.environ['DR_TEST_CASE']
    pod = {
        'metadata': {'name': 'ledger-service-dr-check-abc123', 'namespace': 'dr-verify-987654-2',
                     'uid': 'fixture-replaced-uid' if case == 'pod-replaced-after-read' else 'fixture-pod-uid',
                     'labels': {'app.kubernetes.io/name': 'ledger-service-dr-check'},
                     'ownerReferences': [{'kind': 'ReplicaSet', 'name': 'ledger-service-dr-check-abc123',
                                          'uid': 'fixture-rs', 'controller': True}]},
        'spec': {'containers': [{'name': 'ledger-service',
                                 'image': 'registry.invalid/ledger:fixture@sha256:' + 'a' * 64}]},
        'status': {'conditions': [{'type': 'Ready', 'status': 'True'}],
                   'containerStatuses': [{'name': 'ledger-service', 'ready': True,
                                          'containerID': 'containerd://replacement-container-id'
                                          if case == 'pod-replaced-after-read'
                                          else 'containerd://fixture-container-id',
                                          'imageID': 'docker-pullable://registry.invalid/ledger@sha256:' + 'b' * 64}]},
    }
    print(json.dumps(pod))
elif args[:2] == ['apply', '-f']:
    import yaml
    path = root / 'resources'
    docs = json.loads(path.read_text()) if path.exists() else []
    incoming = [d for d in yaml.safe_load_all(sys.stdin) if d]
    if any(d['kind'] == 'Deployment' for d in incoming):
        if ['networkpolicy', 'ledger-dr-check-isolation'] not in docs:
            sys.exit(1)
    docs += [[d['kind'].lower(), d['metadata']['name']] for d in incoming]
    path.write_text(json.dumps(docs))
elif 'port-forward' in args:
    target = args[args.index('port-forward') + 1]
    kind, name = target.split('/', 1)
    kind = {'svc': 'service', 'deploy': 'deployment'}.get(kind, kind)
    if kind == 'pod':
        assert name == 'ledger-service-dr-check-abc123'
    elif [kind, name] not in json.loads((root / 'resources').read_text()):
        sys.exit(1)
    (root / 'forward-ready').touch()
    def stop(*_):
        (root / 'forward-stopped').touch()
        sys.exit(0)
    signal.signal(signal.SIGTERM, stop)
    while True:
        time.sleep(0.01)
'''
CURL = r'''
import json, os, pathlib, sys, time
root = pathlib.Path(os.environ['DR_TEST_STATE'])
# Model connection retry only when the actual invocation enables it.
tries = 100 if '--retry-connrefused' in sys.argv else 1
for _ in range(tries):
    if (root / 'forward-ready').exists():
        break
    time.sleep(0.01)
else:
    sys.exit(7)
header_file = pathlib.Path(sys.argv[sys.argv.index('--header') + 1].removeprefix('@'))
assert header_file.read_text().startswith('Authorization: Bearer ')
case = os.environ['DR_TEST_CASE']
if case == 'http-failure':
    sys.exit(22)
body = {'fiscalYear': 2026, 'balanced': True, 'accountCount': 2,
        'totalDebit': 100.01, 'totalCredit': 100.01,
        'sections': [{'lines': [
            {'glAccountId': 'account-a', 'currency': 'EUR', 'totalDebit': 100.01, 'totalCredit': 0},
            {'glAccountId': 'account-b', 'currency': 'EUR', 'totalDebit': 0, 'totalCredit': 100.01}]}]}
body.update({'string-boolean': {'balanced': 'True'},
             'unbalanced': {'balanced': False},
             'empty-ledger': {'accountCount': 0, 'totalDebit': 0, 'totalCredit': 0},
             'wrong-year': {'fiscalYear': 2025},
             'mismatched-totals': {'totalCredit': 99.99}}.get(case, {}))
if case == 'cross-currency':
    body['sections'][0]['lines'][1]['currency'] = 'USD'
print(json.dumps(body))
'''

# Epoch clock: real time, except the slow-restore case reports 1801 s between samples.
DATE = r'''
import os, pathlib, subprocess, sys
if os.environ['DR_TEST_CASE'] == 'slow-restore' and sys.argv[1:] == ['-u', '+%s']:
    marker = pathlib.Path(os.environ['DR_TEST_STATE']) / 'clock'
    print(1000 + 1801 if marker.exists() else 1000)
    marker.touch()
    sys.exit(0)
sys.exit(subprocess.run(['/bin/date', *sys.argv[1:]]).returncode)
'''


class DrRestoreWorkflowTest(unittest.TestCase):
    def test_receipt_is_uploaded_only_after_cleanup_and_bound_to_run_attempt(self):
        workflow = yaml.safe_load(WORKFLOW.read_text())
        steps = workflow['jobs']['restore-verify']['steps']
        restore_index = next(i for i, step in enumerate(steps)
                             if step.get('name') == 'Restore, verify, teardown')
        retain_index = next(i for i, step in enumerate(steps)
                            if step.get('name') == 'Retain verified restore receipt')
        self.assertLess(restore_index, retain_index)
        restore = steps[restore_index]['run']
        self.assertLess(restore.rindex('\ncleanup\n'), restore.index('path.write_text('))
        self.assertIn('"workflow_event": os.environ["GITHUB_EVENT_NAME"]', restore)
        self.assertIn('"requested_image_digest": os.environ["IMAGE_DIGEST"]', restore)
        self.assertIn('"runtime_image_digest": os.environ["RUNTIME_IMAGE_DIGEST"]', restore)
        self.assertNotIn('"namespace_deleted": True', restore)
        self.assertEqual(workflow['jobs']['restore-verify']['if'], "github.ref == 'refs/heads/main'")
        checkout = next(s for s in steps if s.get('uses', '').startswith('actions/checkout@'))
        self.assertIs(checkout['with']['persist-credentials'], False)
        retain = steps[retain_index]
        self.assertEqual(retain['with']['retention-days'], 90)
        self.assertEqual(retain['with']['if-no-files-found'], 'error')
        self.assertIn('${{ github.run_id }}-${{ github.run_attempt }}', retain['with']['name'])

    def run_step(self, case):
        doc = yaml.safe_load(WORKFLOW.read_text())
        step = next(s for s in doc['jobs']['restore-verify']['steps']
                    if s.get('name') == 'Restore, verify, teardown')
        with tempfile.TemporaryDirectory(prefix='dr-workflow-test-') as tmp:
            root = Path(tmp)
            for command, source in [('kubectl', KUBECTL), ('curl', CURL), ('date', DATE),
                                    ('sleep', 'import time; time.sleep(0.05)')]:
                path = root / command
                path.write_text(f'#!{sys.executable}\n' + source)
                path.chmod(0o755)
            env = dict(os.environ, PATH=str(root) + os.pathsep + os.environ['PATH'],
                       DR_TEST_STATE=tmp, DR_TEST_CASE=case, GITHUB_RUN_ID='987654',
                       GITHUB_RUN_ATTEMPT='2', GITHUB_STEP_SUMMARY=str(root / 'summary'),
                       FISCAL_YEAR='2026', RUNNER_TEMP=tmp, GITHUB_SHA='b' * 40,
                       GITHUB_EVENT_NAME='schedule')
            result = subprocess.run(['bash', '-c', step['run']], cwd=ROOT, env=env,
                                    capture_output=True, text=True, timeout=30)
            calls = [json.loads(s) for s in (root / 'calls').read_text().splitlines()]
            if (root / 'auth-directory').exists():
                self.assertFalse(Path((root / 'auth-directory').read_text()).exists(),
                                 'temporary bearer credentials must be removed on success and failure')
            receipt_path = root / 'dr-restore-receipt.json'
            if result.returncode:
                self.assertFalse(receipt_path.exists(), 'failed restore or teardown must not emit a receipt')
            else:
                receipt = json.loads(receipt_path.read_text())
                self.assertEqual(receipt['workflow_path'], '.github/workflows/dr-restore-verify.yml')
                self.assertEqual(receipt['run_id'], '987654')
                self.assertEqual(receipt['workflow_event'], 'schedule')
                self.assertEqual(receipt['run_attempt'], 2)
                self.assertEqual(receipt['source_commit'], 'b' * 40)
                self.assertEqual(receipt['requested_image_digest'], 'a' * 64)
                self.assertEqual(receipt['runtime_image_digest'], 'b' * 64)
                self.assertEqual(receipt['runtime_digest_equivalence'], 'unverified')
                self.assertIs(receipt['restore_verified'], True)
                self.assertIs(receipt['namespace_deleted'], True)
                self.assertEqual(receipt['fiscal_year'], 2026)
                self.assertEqual(receipt['rto_target_seconds'], 1800)
                self.assertEqual(receipt['result'], 'verified-ledger-restore')
                self.assertGreaterEqual(receipt['restore_check_seconds'], 0)
                self.assertIs(receipt['rto_target_met'], True)
                self.assertIsNone(receipt['rpo_seconds'])
                self.assertEqual(receipt['checks'], [
                    'restored_database_ready', 'ledger_ready', 'trial_balance_verified', 'namespace_deleted',
                ])
                self.assertNotIn('totalDebit', receipt_path.read_text())
                self.assertNotIn('Bearer', receipt_path.read_text())
                self.assertNotIn('registry.invalid', receipt_path.read_text())
            return result, calls, (root / 'forward-stopped').exists()

    def test_restore_check_reaches_the_workload_created_by_templates(self):
        result, calls, stopped = self.run_step('success')
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue(any(c[:2] == ['delete', 'namespace'] for c in calls))
        self.assertTrue(stopped, 'port-forward must be reaped during cleanup')
        self.assertTrue(any('port-forward' in c and c[c.index('port-forward') + 1] ==
                            'pod/ledger-service-dr-check-abc123' for c in calls))

    def test_unqualified_rollout_image_fails_before_restore_workload(self):
        result, calls, stopped = self.run_step('unqualified-image')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any(c[:2] == ['create', 'namespace'] for c in calls))
        self.assertFalse(any(c[:2] == ['delete', 'namespace'] for c in calls))
        self.assertFalse(any(c[:2] == ['apply', '-f'] for c in calls))
        self.assertFalse(any('port-forward' in c for c in calls))
        self.assertFalse(stopped)

    def test_malformed_image_reference_fails_before_namespace_creation(self):
        result, calls, stopped = self.run_step('malformed-image-reference')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any(c[:2] == ['create', 'namespace'] for c in calls))
        self.assertFalse(any(c[:2] == ['apply', '-f'] for c in calls))
        self.assertFalse(any('port-forward' in c for c in calls))
        self.assertFalse(stopped)

    def test_runtime_config_digest_is_not_misreported_as_repository_digest(self):
        result, calls, stopped = self.run_step('runtime-config-digest')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any('port-forward' in c for c in calls))
        self.assertTrue(any(c[:2] == ['delete', 'namespace'] for c in calls))
        self.assertFalse(stopped)

    def test_runtime_digest_from_another_repository_is_rejected(self):
        result, calls, stopped = self.run_step('runtime-repository-mismatch')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any('port-forward' in c for c in calls))
        self.assertTrue(any(c[:2] == ['delete', 'namespace'] for c in calls))
        self.assertFalse(stopped)

    def test_ambiguous_ready_pods_fail_closed(self):
        result, calls, stopped = self.run_step('ambiguous-ready-pods')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any('port-forward' in c for c in calls))
        self.assertTrue(any(c[:2] == ['delete', 'namespace'] for c in calls))
        self.assertFalse(stopped)

    def test_pod_replacement_between_digest_sample_and_response_fails_closed(self):
        result, calls, stopped = self.run_step('pod-replaced-after-read')
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue(any('port-forward' in c for c in calls))
        self.assertTrue(any(c[:2] == ['delete', 'namespace'] for c in calls))
        self.assertTrue(stopped)

    def test_policy_failure_aborts_before_restoring_or_starting_workloads(self):
        result, calls, stopped = self.run_step('policy-failure')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any(c[:2] == ['apply', '-f'] for c in calls))
        self.assertFalse(any('port-forward' in c for c in calls))
        self.assertTrue(any(c[:2] == ['delete', 'namespace'] for c in calls))
        self.assertFalse(stopped)

    def test_isolation_selects_check_pod_and_only_restored_database_and_dns(self):
        templates = ROOT / 'openbank-infra/gitops/dr-restore-templates'
        roles = list(yaml.safe_load_all((ROOT / 'openbank-infra/gitops/components/platform/dr-runner-rbac.yaml').read_text()))
        # The policy body is a CEL expression; its generated output is checked against this
        # same expectation by the Kyverno CLI in test-dr-network-policy-generation.py.
        spec = importlib.util.spec_from_file_location(
            'dr_generation', ROOT / '.github/scripts/test-dr-network-policy-generation.py')
        generation = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(generation)
        policy = generation.EXPECTED_ISOLATION
        self.assertIn('ledger-dr-check-isolation', generation.POLICY.read_text())
        pod = yaml.safe_load((templates / 'ledger-service-dr-check.yaml.tmpl').read_text())['spec']['template']
        self.assertEqual(policy['podSelector']['matchLabels'], pod['metadata']['labels'])
        self.assertEqual(set(policy['policyTypes']), {'Ingress', 'Egress'})
        self.assertEqual(policy['ingress'], [])
        self.assertEqual(policy['egress'], [
            {'to': [{'podSelector': {'matchLabels': {'cnpg.io/cluster': 'ledger-db-restored'}}}],
             'ports': [{'protocol': 'TCP', 'port': 5432}]},
            {'to': [{'namespaceSelector': {'matchLabels': {'kubernetes.io/metadata.name': 'kube-system'}},
                     'podSelector': {'matchLabels': {'k8s-app': 'kube-dns'}}}],
             'ports': [{'protocol': 'UDP', 'port': 53}, {'protocol': 'TCP', 'port': 53}]}])
        self.assertIs(pod['spec']['automountServiceAccountToken'], False)
        grants = [r for r in roles[0]['rules'] if 'networkpolicies' in r['resources']]
        self.assertEqual(grants, [{'apiGroups': ['networking.k8s.io'], 'resources': ['networkpolicies'], 'resourceNames': ['ledger-dr-check-isolation'], 'verbs': ['get']}])

    def test_ephemeral_credentials_are_viewer_only_signed_and_private(self):
        spec = importlib.util.spec_from_file_location('dr_credentials', ROOT / '.github/scripts/dr-check-credentials.py')
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            before = int(time.time())
            module.generate(directory)
            after = int(time.time())
            self.assertEqual({p.name for p in directory.iterdir()}, {'public-key', 'authorization-header'})
            self.assertEqual(directory.stat().st_mode & 0o777, 0o700)
            self.assertEqual((directory / 'authorization-header').stat().st_mode & 0o777, 0o600)
            token = (directory / 'authorization-header').read_text().strip().removeprefix('Authorization: Bearer ')
            header, body, signature = token.split('.')
            decode = lambda value: base64.urlsafe_b64decode(value + '=' * (-len(value) % 4))
            claims = json.loads(decode(body))
            self.assertEqual(claims['groups'], ['ROLE_VIEWER'])
            self.assertGreaterEqual(claims['iat'], before)
            self.assertLessEqual(claims['iat'], after)
            self.assertEqual(claims['exp'] - claims['iat'], 3600)
            self.assertEqual(claims['iss'], 'urn:openbank:dr-check')
            self.assertEqual(claims['aud'], 'openbank-dr-check')
            key = directory / 'key.der'
            key.write_bytes(base64.b64decode((directory / 'public-key').read_text()))
            sig = directory / 'signature'
            sig.write_bytes(decode(signature))
            command = ['openssl', 'dgst', '-sha256', '-verify', str(key), '-keyform', 'DER', '-signature', str(sig)]
            self.assertEqual(subprocess.run(command, input=f'{header}.{body}'.encode(), capture_output=True).returncode, 0)
            self.assertNotEqual(subprocess.run(command, input=f'{header}.{body}x'.encode(), capture_output=True).returncode, 0)

    def test_check_workload_mounts_its_scoped_runtime_health_configuration(self):
        templates = ROOT / 'openbank-infra/gitops/dr-restore-templates'
        pod = yaml.safe_load((templates / 'ledger-service-dr-check.yaml.tmpl').read_text())['spec']['template']['spec']
        container = pod['containers'][0]
        env = {item['name']: item.get('value') for item in container['env']}
        self.assertEqual(env['QUARKUS_CONFIG_LOCATIONS'], 'file:/etc/openbank-dr/application.properties')
        mount = next(m for m in container['volumeMounts'] if m['mountPath'] == '/etc/openbank-dr')
        self.assertIs(mount['readOnly'], True)
        volume = next(v for v in pod['volumes'] if v['name'] == mount['name'])
        self.assertEqual(volume['configMap'], {
            'name': 'ledger-dr-check-auth',
            'items': [{'key': 'dr-check.properties', 'path': 'application.properties'}]})
        properties = dict(line.split('=', 1) for line in
                          (templates / 'ledger-dr-check.properties').read_text().splitlines()
                          if line and not line.startswith('#'))
        self.assertEqual(properties, {
            'config_ordinal': '500',
            'quarkus.smallrye-health.check."io.quarkus.redis.runtime.client.health.RedisHealthCheck".enabled': 'false',
            'mp.messaging.outgoing.ledger-events-out.health-enabled': 'false',
        })

    def test_check_workload_uses_only_local_viewer_verification(self):
        template = ROOT / 'openbank-infra/gitops/dr-restore-templates/ledger-service-dr-check.yaml.tmpl'
        pod = yaml.safe_load(template.read_text())['spec']['template']['spec']
        env = {item['name']: item for item in pod['containers'][0]['env']}
        for name, expected in {
            'QUARKUS_OIDC_TENANT_ENABLED': 'true',
            'QUARKUS_OIDC_AUTH_SERVER_URL': '',
            'QUARKUS_OIDC_DISCOVERY_ENABLED': 'false',
            'QUARKUS_OIDC_TOKEN_ISSUER': 'urn:openbank:dr-check',
            'QUARKUS_OIDC_TOKEN_AUDIENCE': 'openbank-dr-check',
            'QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH': 'groups',
            'QUARKUS_OIDC_CLIENT_CLIENT_ENABLED': 'false',
        }.items():
            with self.subTest(setting=name):
                self.assertEqual(env[name]['value'], expected)
        self.assertEqual(env['QUARKUS_OIDC_PUBLIC_KEY']['valueFrom'],
                         {'configMapKeyRef': {'name': 'ledger-dr-check-auth', 'key': 'public-key'}})

    def test_check_workload_disables_background_database_mutations(self):
        template = ROOT / 'openbank-infra/gitops/dr-restore-templates/ledger-service-dr-check.yaml.tmpl'
        pod = yaml.safe_load(template.read_text())['spec']['template']['spec']
        env = {item['name']: item.get('value') for item in pod['containers'][0]['env']}
        for name in ('QUARKUS_SCHEDULER_ENABLED', 'OPENBANK_OUTBOX_DISPATCH_ENABLED',
                     'QUARKUS_FLYWAY_MIGRATE_AT_START'):
            with self.subTest(setting=name):
                self.assertEqual(env.get(name), 'false')

    def test_restored_checker_receives_only_the_managed_reader_credential(self):
        templates = ROOT / 'openbank-infra/gitops/dr-restore-templates'
        cluster = yaml.safe_load((templates / 'cnpg-recovery-cluster.yaml.tmpl').read_text())
        reader = cluster['spec']['managed']['roles']
        self.assertEqual(reader, [{
            'name': 'ledger_dr_check', 'ensure': 'present', 'login': True, 'inherit': True,
            'superuser': False, 'createdb': False, 'createrole': False,
            'replication': False, 'bypassrls': False, 'inRoles': ['pg_read_all_data'],
            'passwordSecret': {'name': 'ledger-dr-check-db'},
        }])
        pod = yaml.safe_load((templates / 'ledger-service-dr-check.yaml.tmpl').read_text())['spec']['template']['spec']
        env = {item['name']: item for item in pod['containers'][0]['env']}
        for name, key in [('QUARKUS_DATASOURCE_USERNAME', 'username'), ('POSTGRES_PASSWORD', 'password')]:
            self.assertEqual(env[name]['valueFrom'],
                             {'secretKeyRef': {'name': 'ledger-dr-check-db', 'key': key}})
        rbac = list(yaml.safe_load_all((ROOT / 'openbank-infra/gitops/components/platform/dr-runner-rbac.yaml').read_text()))
        self.assertFalse(any('secrets' in rule['resources'] for rule in rbac[0]['rules']))

    def test_recovery_uses_source_archive_and_application_identity(self):
        templates = ROOT / 'openbank-infra/gitops/dr-restore-templates'
        source = next(d for d in yaml.safe_load_all(
            (ROOT / 'openbank-infra/gitops/components/ledger/postgres.yaml').read_text())
            if d and d.get('kind') == 'Cluster')
        restored = yaml.safe_load((templates / 'cnpg-recovery-cluster.yaml.tmpl').read_text())
        recovery = restored['spec']['bootstrap']['recovery']
        external = next(c for c in restored['spec']['externalClusters']
                        if c['name'] == recovery['source'])
        source_store = source['spec']['backup']['barmanObjectStore']
        store = external['barmanObjectStore']
        self.assertEqual(store['destinationPath'], source_store['destinationPath'])
        self.assertEqual(store.get('serverName'),
                         source_store.get('serverName', source['metadata']['name']))
        identity = source['spec']['bootstrap']['initdb']
        self.assertEqual(recovery.get('database'), identity['database'])
        self.assertEqual(recovery.get('owner'), identity['owner'])

    def test_trial_balance_numbers_are_checked_without_float_rounding(self):
        script = ROOT / '.github/scripts/dr-check-trial-balance.py'
        prefix = ('{"balanced":true,"fiscalYear":2026,"accountCount":2,'
                  '"sections":[{"lines":['
                  '{"glAccountId":"a","currency":"EUR","totalDebit":0.1,"totalCredit":0},'
                  '{"glAccountId":"b","currency":"EUR","totalDebit":0,"totalCredit":0.1}]}],')
        cases = [
            ('"totalDebit":0.1,"totalCredit":0.10}', True),
            ('"totalDebit":9007199254740992.01,"totalCredit":9007199254740992.02}', False),
            ('"totalDebit":NaN,"totalCredit":NaN}', False),
            ('"totalDebit":Infinity,"totalCredit":Infinity}', False),
            ('"totalDebit":-1,"totalCredit":-1}', False),
            ('"totalDebit":0,"totalCredit":0}', False),
            ('"totalDebit":true,"totalCredit":true}', False),
            ('"totalDebit":"1","totalCredit":"1"}', False),
            ('"totalDebit":1}', False),
        ]
        for suffix, accepted in cases:
            with self.subTest(suffix=suffix):
                result = subprocess.run([sys.executable, str(script), '2026'],
                                        input=prefix + suffix, capture_output=True, text=True, timeout=5)
                self.assertEqual(result.returncode == 0, accepted, result.stderr)
        for body in ('[]', 'null', '{', '{"balanced":true}',
                     '{"balanced":true,"fiscalYear":2026,"accountCount":true}'):
            with self.subTest(body=body):
                result = subprocess.run([sys.executable, str(script), '2026'],
                                        input=body, capture_output=True, text=True, timeout=5)
                self.assertNotEqual(result.returncode, 0)

    def test_trial_balance_lines_prove_per_currency_balance_and_summary_consistency(self):
        script = ROOT / '.github/scripts/dr-check-trial-balance.py'
        body = {'balanced': True, 'fiscalYear': 2026, 'accountCount': 2,
                'totalDebit': 3, 'totalCredit': 3, 'sections': [{'lines': [
                    {'glAccountId': 'a', 'currency': 'EUR', 'totalDebit': 1, 'totalCredit': 0},
                    {'glAccountId': 'b', 'currency': 'EUR', 'totalDebit': 0, 'totalCredit': 1},
                    {'glAccountId': 'a', 'currency': 'USD', 'totalDebit': 2, 'totalCredit': 0},
                    {'glAccountId': 'b', 'currency': 'USD', 'totalDebit': 0, 'totalCredit': 2},
                ]}]}
        def check(value, accepted):
            result = subprocess.run([sys.executable, str(script), '2026'],
                                    input=json.dumps(value), capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode == 0, accepted, result.stderr)
        check(body, True)
        for field, value in [('accountCount', 3), ('sections', []), ('sections', None),
                             ('totalDebit', 4), ('totalCredit', 4)]:
            with self.subTest(field=field, value=value):
                check(dict(body, **{field: value}), False)
        for field, value in [('currency', 'GBP'), ('currency', None), ('currency', ''),
                             ('glAccountId', ''), ('totalDebit', -1), ('totalDebit', None)]:
            with self.subTest(field=field, value=value):
                changed = json.loads(json.dumps(body))
                changed['sections'][0]['lines'][0][field] = value
                check(changed, False)
        duplicate = json.loads(json.dumps(body))
        duplicate['sections'][0]['lines'].append(duplicate['sections'][0]['lines'][0])
        check(duplicate, False)
        # Both currencies can balance while the summary lies about the amount.
        check(dict(body, totalDebit=4, totalCredit=4), False)
        # Default Decimal arithmetic precision must not erase a small posting next
        # to a large one: the lines total 1e30 + 1, not the advertised 1e30.
        large = json.loads(json.dumps(body))
        large['sections'][0]['lines'][0]['totalDebit'] = 1e30
        large['sections'][0]['lines'][1]['totalCredit'] = 1e30
        large['sections'][0]['lines'][2]['totalDebit'] = 1
        large['sections'][0]['lines'][3]['totalCredit'] = 1
        large.update(totalDebit=1e30, totalCredit=1e30)
        check(large, False)

    def test_restore_over_rto_target_fails_without_receipt(self):
        result, calls, stopped = self.run_step('slow-restore')
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn('over the 1800s target', result.stdout)
        self.assertNotIn('restore verified:', result.stdout)
        self.assertTrue(any(c[:2] == ['delete', 'namespace'] for c in calls))
        self.assertTrue(stopped)

    def test_cleanup_failure_is_not_a_successful_drill(self):
        result, _, stopped = self.run_step('delete-failure')
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue(stopped)

    def test_existing_namespace_is_never_deleted(self):
        result, calls, _ = self.run_step('collision')
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any(c[:2] == ['delete', 'namespace'] for c in calls))

    def test_failed_verification_cleans_only_its_resources(self):
        for case in ['http-failure', 'unbalanced', 'string-boolean', 'empty-ledger',
                     'wrong-year', 'mismatched-totals', 'cross-currency']:
            with self.subTest(case=case):
                result, calls, stopped = self.run_step(case)
                self.assertNotEqual(result.returncode, 0)
                self.assertTrue(any(c[:2] == ['delete', 'namespace'] for c in calls))
                self.assertTrue(stopped, 'failed checks must reap port-forward too')
                self.assertNotIn('restore verified:', result.stdout)


if __name__ == '__main__':
    suite = unittest.main(exit=False)
    print(f'SUBJECTS={int(WORKFLOW.is_file())}  # executed DR workflow')
    sys.exit(0 if suite.result.wasSuccessful() else 1)
