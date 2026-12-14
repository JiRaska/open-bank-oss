#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0

import copy
import hashlib
import io
import json
from pathlib import Path
import runpy
import stat
import tempfile
import unittest
import urllib.parse
import zipfile
from unittest.mock import patch

import yaml

ROOT = Path(__file__).resolve().parents[3]
MODULE = runpy.run_path(str(ROOT / '.github/scripts/transaction-compat-broker-qualification.py'))
REPO, SERVICE = MODULE['REPO'], MODULE['SERVICE']
CONTROL, RUNTIME, PACT, BALANCE, LEDGER = (c * 40 for c in 'abcde')
PINS = {'openbank-balance-service': BALANCE, 'openbank-ledger-service': LEDGER}
BROKER = 'https://broker.example.test'
CONTENT = '1' * 40


class BrokerQualificationTest(unittest.TestCase):
    def setUp(self):
        self.run = dict(id=19, event='workflow_dispatch', head_branch='main', head_sha=CONTROL,
                        path=MODULE['PRODUCER_PATH'], status='completed', conclusion='success', run_attempt=3,
                        repository={'full_name': REPO}, head_repository={'full_name': REPO})
        self.jobs = [dict(name=f'{lane} worker Pact evidence', run_attempt=3, head_sha=CONTROL,
                          status='completed', conclusion='success') for lane in MODULE['LANES']]
        self.artifacts = [dict(id=i, name=f'transaction-compat-handoff-{lane}-3', expired=False,
                               size_in_bytes=100, digest='sha256:' + 'f' * 64)
                          for i, lane in enumerate(MODULE['LANES'], 121)]
        self.matrix = {'summary': {'deployable': True, 'failed': 0, 'unknown': 0, 'ignored': 0}, 'matrix': [
            {'consumer': {'name': SERVICE, 'version': {'number': RUNTIME}},
             'provider': {'name': provider, 'version': {'number': version}}, 'verificationResult': {
                 'success': True, '_links': {'self': {'href':
                     f'{BROKER}/pacts/provider/{provider}/consumer/{SERVICE}/pact-version/{CONTENT}'
                     '/metadata/fixture/verification-results/44'}},
             }}
            for provider, version in PINS.items()
        ]}

    def api(self, path):
        paths = {
            'actions/runs/19': self.run,
            'actions/runs/19/attempts/3/jobs?per_page=100': {'total_count': len(self.jobs), 'jobs': self.jobs},
            'actions/runs/19/artifacts?per_page=100': {'total_count': len(self.artifacts), 'artifacts': self.artifacts},
        }
        return json.dumps(paths[path]).encode()

    def test_exact_run_requires_both_lanes_at_current_workflow_sha(self):
        selected = MODULE['locate_artifacts'](19, CONTROL, self.api)
        self.assertEqual(list(selected), ['legacy', 'candidate'])
        self.assertEqual(selected['legacy']['id'], 121)

    def test_rejects_wrong_repo_event_ref_workflow_or_sha(self):
        for field in ('head_branch', 'head_sha', 'path', 'event', 'status', 'conclusion'):
            with self.subTest(field=field):
                saved = self.run[field]
                self.run[field] = 'unapproved'
                with self.assertRaisesRegex(ValueError, 'exact protected-main producer'):
                    MODULE['locate_artifacts'](19, CONTROL, self.api)
                self.run[field] = saved
        self.run['head_repository']['full_name'] = 'another/fork'
        with self.assertRaisesRegex(ValueError, 'exact protected-main producer'):
            MODULE['locate_artifacts'](19, CONTROL, self.api)

    def test_rejects_failed_or_wrong_attempt_lane(self):
        self.jobs[0]['conclusion'] = 'skipped'
        with self.assertRaisesRegex(ValueError, 'both exact handoff lanes'):
            MODULE['locate_artifacts'](19, CONTROL, self.api)
        self.jobs[0]['conclusion'] = 'success'
        self.jobs[0]['run_attempt'] = 1
        with self.assertRaisesRegex(ValueError, 'both exact handoff lanes'):
            MODULE['locate_artifacts'](19, CONTROL, self.api)

    def test_rejects_duplicate_or_expired_attempt_artifact(self):
        self.artifacts.append(self.artifacts[0])
        with self.assertRaisesRegex(ValueError, 'duplicate handoff artifact'):
            MODULE['locate_artifacts'](19, CONTROL, self.api)
        self.artifacts.pop()
        self.artifacts[0]['expired'] = True
        with self.assertRaisesRegex(ValueError, 'unavailable or lacks its GitHub digest'):
            MODULE['locate_artifacts'](19, CONTROL, self.api)

    def archive(self, *, extra=None, symlink=False):
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, 'w') as zip_file:
            name = zipfile.ZipInfo('handoff.json')
            if symlink:
                name.external_attr = (stat.S_IFLNK | 0o777) << 16
            zip_file.writestr(name, '{}')
            for provider, (case, _) in MODULE['HANDOFF']['PACT_FILES'].items():
                zip_file.writestr(f'{SERVICE}-{provider}.json', '{}')
                zip_file.writestr(f'TEST-com.openbank.transaction.contract.{case}.xml', '<testsuite/>')
            if extra is not None:
                zip_file.writestr(extra, '{}')
        binary = archive.getvalue()
        item = {'id': 12, 'size_in_bytes': len(binary), 'digest': f'sha256:{hashlib.sha256(binary).hexdigest()}'}
        return item, binary

    def test_archive_requires_exact_digest_and_fixed_members(self):
        item, binary = self.archive()
        files = MODULE['artifact_files'](item, lambda _: binary)
        self.assertEqual(len(files), 5)
        with self.assertRaisesRegex(ValueError, 'size and digest'):
            MODULE['artifact_files'](item, lambda _: bytes([binary[0] ^ 1]) + binary[1:])
        item, binary = self.archive(extra='../escape')
        with self.assertRaisesRegex(ValueError, 'unexpected file set'):
            MODULE['artifact_files'](item, lambda _: binary)
        item, binary = self.archive(symlink=True)
        with self.assertRaisesRegex(ValueError, 'nonregular member'):
            MODULE['artifact_files'](item, lambda _: binary)

    def test_handoff_reverifies_both_pacts_from_companion_and_rejects_one_ledger_case(self):
        runtime = {'lane': 'legacy', 'source': RUNTIME, 'pact': {'commit': PACT}}
        manifest = runtime | {'contracts': {}, 'publication_ready': False, 'deployment_performed': False}
        files = {}
        signed = {}
        for provider, (test, count) in MODULE['HANDOFF']['PACT_FILES'].items():
            file = f'{SERVICE}-{provider}.json'
            data = json.dumps({
                'consumer': {'name': SERVICE}, 'provider': {'name': provider},
                'interactions': [{'description': f'case {i}'} for i in range(count)],
            }).encode()
            signed[f'{PACT}:pacts/{file}'] = data
            files[file] = data
            report = f'TEST-com.openbank.transaction.contract.{test}.xml'
            cases = ''.join(f'<testcase name="case {i}"/>' for i in range(count))
            files[report] = f'<testsuite>{cases}</testsuite>'.encode()
            manifest['contracts'][provider] = {'sha256': hashlib.sha256(data).hexdigest(), 'interactions': count}
        files['handoff.json'] = json.dumps(manifest).encode()
        verify = MODULE['verify_handoff']
        with tempfile.TemporaryDirectory() as temporary, patch.dict(MODULE['HANDOFF'], {
            'obtain_source': lambda *_: PACT, 'validate': lambda *_, **__: runtime,
        }), patch.dict(verify.__globals__, {'git': lambda _, spec: signed[spec]}):
            self.assertEqual(verify(CONTROL, 'legacy', files, Path(temporary)), manifest)
            ledger_report = next(name for name in files if 'LedgerPost' in name)
            files[ledger_report] = b'<testsuite><testcase name="ordinary"/></testsuite>'
            with self.assertRaisesRegex(ValueError, 'expected distinct interactions'):
                verify(CONTROL, 'legacy', files, Path(temporary))

    def test_publisher_labels_only_runtime_and_compatibility_lane(self):
        files = {f'{SERVICE}-{provider}.json': json.dumps({
            'consumer': {'name': SERVICE}, 'provider': {'name': provider},
            'interactions': [{'description': f'fixture {i}'} for i in range(MODULE['SELECTOR']['PROVIDERS'][provider])],
        }).encode() for provider in PINS}
        payload = MODULE['publication_body']({'lane': 'candidate', 'source': RUNTIME, 'pact': {'commit': PACT}}, files, 19)
        self.assertEqual(payload['pacticipantVersionNumber'], RUNTIME)
        self.assertEqual(payload['branch'], 'adr-0355-compat-candidate')
        self.assertEqual(payload['tags'], ['adr-0355-compat-candidate'])
        self.assertEqual({value['providerName'] for value in payload['contracts']}, set(PINS))

    def test_hosted_requalification_has_no_broker_credentials_or_write_operation(self):
        workflow_path = ROOT / MODULE['WORKFLOW_PATH']
        content = workflow_path.read_text()
        workflow = yaml.safe_load(content)
        self.assertEqual(workflow['permissions'], {'contents': 'read', 'actions': 'read'})
        inputs = workflow.get('on', workflow.get(True))['workflow_dispatch']['inputs']
        self.assertEqual(set(inputs), {'handoff_run'})
        self.assertNotIn('secrets.', content)
        self.assertNotIn('PACT_BROKER_', content)
        self.assertIn('transaction-compat-broker-qualification.py preflight', content)

    def test_matrix_requires_every_exact_positive_edge(self):
        MODULE['verify_matrix'](json.dumps(self.matrix), RUNTIME, PINS, BROKER)
        for update in (
            {'verificationResult': None}, {'verificationResult': {'success': False}}, {'ignored': True},
            {'consumer': {'name': SERVICE, 'version': {'number': PACT}}},
            {'provider': {'name': 'openbank-balance-service', 'version': {'number': CONTROL}}},
        ):
            with self.subTest(update=update):
                changed = copy.deepcopy(self.matrix)
                changed['matrix'][0].update(update)
                with self.assertRaises(ValueError):
                    MODULE['verify_matrix'](json.dumps(changed), RUNTIME, PINS, BROKER)
        self.matrix['matrix'].pop()
        with self.assertRaisesRegex(ValueError, 'required exact provider rows'):
            MODULE['verify_matrix'](json.dumps(self.matrix), RUNTIME, PINS, BROKER)

    def test_matrix_rejects_deployable_with_ignored_or_unknown_rows(self):
        for key in ('unknown', 'ignored', 'failed'):
            with self.subTest(key=key):
                updated = copy.deepcopy(self.matrix)
                updated['summary'][key] = 1
                with self.assertRaisesRegex(ValueError, 'not completely qualified'):
                    MODULE['verify_matrix'](json.dumps(updated), RUNTIME, PINS, BROKER)

    def test_matrix_requires_immutable_version_link_on_reviewed_origin(self):
        versions = MODULE['verify_matrix'](json.dumps(self.matrix), RUNTIME, PINS, BROKER)
        self.assertEqual(versions, {provider: CONTENT for provider in PINS})
        link = self.matrix['matrix'][0]['verificationResult']['_links']['self']
        link['href'] = link['href'].replace(BROKER, 'https://other.example.test')
        with self.assertRaisesRegex(ValueError, 'immutable Pact at the reviewed origin'):
            MODULE['verify_matrix'](json.dumps(self.matrix), RUNTIME, PINS, BROKER)

    def publish_fixture(self):
        files = {f'{SERVICE}-{provider}.json': json.dumps({
            'consumer': {'name': SERVICE}, 'provider': {'name': provider},
            'interactions': [{'description': f'fixture {i}'} for i in range(MODULE['SELECTOR']['PROVIDERS'][provider])],
        }).encode() for provider in PINS}
        return [({'lane': 'legacy', 'source': RUNTIME}, files), ({'lane': 'candidate', 'source': CONTROL}, files)]

    def test_refuses_conflicting_second_lane_before_any_post(self):
        calls = []
        def request(url, env, *, body=None, allow_missing=False):
            calls.append(url)
            self.assertIsNone(body)
            if url.endswith(CONTROL) and 'openbank-ledger-service' in url:
                return json.dumps({'consumer': {'name': SERVICE}, 'provider': {'name': 'openbank-ledger-service'},
                                   'interactions': [{'description': 'different'}]}).encode()
            return None
        with self.assertRaisesRegex(ValueError, 'already has different content'):
            MODULE['publish_exact'](self.publish_fixture(), 19, {}, BROKER, request=request)
        self.assertEqual(len(calls), 4)

    def test_publishes_only_missing_contracts_and_validates_both_readbacks(self):
        verified = self.publish_fixture()
        entries = {(RUNTIME, provider): verified[0][1][f'{SERVICE}-{provider}.json'] for provider in PINS}
        calls = []
        def request(url, env, *, body=None, allow_missing=False):
            calls.append(('POST' if body else 'GET', allow_missing))
            if body is not None:
                payload = json.loads(body)
                self.assertEqual(payload['pacticipantVersionNumber'], CONTROL)
                for provider in PINS:
                    entries[(CONTROL, provider)] = verified[1][1][f'{SERVICE}-{provider}.json']
                return b'{}'
            return entries.get((url.rsplit('/',1)[1], url.split('/provider/')[1].split('/')[0]))
        MODULE['publish_exact'](verified, 19, {}, BROKER, request=request)
        self.assertEqual(calls[:4], [('GET', True)] * 4)
        self.assertEqual(calls.count(('POST', False)), 1)
        self.assertEqual(calls.count(('GET', False)), 4)

    def test_rejects_different_readback_after_native_post(self):
        verified = self.publish_fixture()
        def request(url, env, *, body=None, allow_missing=False):
            if allow_missing:
                return None
            if body:
                return b'{}'
            provider = url.split('/provider/')[1].split('/')[0]
            return json.dumps({'consumer': {'name': SERVICE}, 'provider': {'name': provider},
                               'interactions': [{'description': 'unexpected readback'}]}).encode()
        with self.assertRaisesRegex(ValueError, 'already has different content'):
            MODULE['publish_exact'](verified, 19, {}, BROKER, request=request)

    def test_native_matrix_query_names_only_exact_selected_pair(self):
        url = MODULE['matrix_url']('https://broker.example.test', RUNTIME, {'openbank-balance-service': BALANCE})
        parsed = urllib.parse.urlsplit(url)
        self.assertEqual(parsed.path, '/matrix')
        self.assertEqual(urllib.parse.parse_qsl(parsed.query), [
            ('latestby', 'cvpv'), ('q[][pacticipant]', SERVICE), ('q[][version]', RUNTIME),
            ('q[][pacticipant]', 'openbank-balance-service'), ('q[][version]', BALANCE),
        ])


if __name__ == '__main__':
    unittest.main()
