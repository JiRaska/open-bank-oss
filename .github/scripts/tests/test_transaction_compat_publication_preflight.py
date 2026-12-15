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
from unittest.mock import patch
import zipfile

import yaml

ROOT = Path(__file__).resolve().parents[3]
MODULE = runpy.run_path(str(ROOT / '.github/scripts/transaction-compat-publication-preflight.py'))
GLOBALS = MODULE['preflight'].__globals__
OCI, BROKER = MODULE['OCI'], MODULE['BROKER']
REPO, SERVICE, LANES = (MODULE[key] for key in ('REPO', 'SERVICE', 'LANES'))
CONTROL, LEGACY, CANDIDATE, BALANCE, LEDGER = (c * 40 for c in 'abcde')
PINS = {'openbank-balance-service': BALANCE, 'openbank-ledger-service': LEDGER}
SOURCES = {'legacy': LEGACY, 'candidate': CANDIDATE}


class PublicationPreflightTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.verified = {
            lane: {'control': CONTROL, 'lane': lane, 'source': runtime,
                   'pact': {'commit': runtime[0] * 39 + 'f', 'runtime_parent': runtime},
                   'publication_ready': False, 'deployment_performed': False}
            for lane, runtime in SOURCES.items()
        }
        self.handoffs = {'legacy': {'digest': 'sha256:' + '7' * 64}, 'candidate': {'digest': 'sha256:' + '8' * 64}}
        archive_digests = {lane: item['digest'] for lane, item in self.handoffs.items()}
        self.pacts = {}
        self.receipt = {
            'stage': 'verify', 'control': CONTROL, 'handoff_run': 101, 'runtime_sources': SOURCES,
            'providers': PINS, 'qualified': True, 'qualified_pacts': {}, 'handoff_archives': archive_digests,
        }
        for lane in LANES:
            self.pacts[lane] = {}
            rows = {}
            for provider, (_, count) in MODULE['HANDOFF']['PACT_FILES'].items():
                contract = {'consumer': {'name': SERVICE}, 'provider': {'name': provider},
                            'interactions': [{'description': f'{lane} case {i}'} for i in range(count)]}
                document = json.dumps(contract).encode()
                self.pacts[lane][f'{SERVICE}-{provider}.json'] = document
                canonical, _ = MODULE['SELECTOR']['canonical_contract'](document, provider)
                rows[provider] = {'pact_version': '7' * 40, 'canonical_sha256': OCI['sha256'](canonical)}
            self.receipt['qualified_pacts'][lane] = rows

    def check_broker(self, receipt):
        return MODULE['verify_broker'](receipt, CONTROL, 101, SOURCES, PINS, self.receipt['handoff_archives'], self.pacts)

    def test_exact_broker_positive_rows_and_canonical_content(self):
        self.assertEqual(self.check_broker(self.receipt), self.receipt['qualified_pacts'])
        for changes in ({'qualified': False}, {'stage': 'preflight'}, {'handoff_run': 102},
                        {'providers': dict(PINS, **{'openbank-ledger-service': CONTROL})}):
            with self.subTest(changes=changes):
                with self.assertRaisesRegex(ValueError, 'exact positive qualification'):
                    self.check_broker(self.receipt | changes)
        receipt = copy.deepcopy(self.receipt)
        del receipt['qualified_pacts']['candidate']['openbank-ledger-service']
        with self.assertRaisesRegex(ValueError, 'both exact providers'):
            self.check_broker(receipt)
        receipt = copy.deepcopy(self.receipt)
        receipt['qualified_pacts']['legacy']['openbank-ledger-service'] = (
            receipt['qualified_pacts']['candidate']['openbank-ledger-service'])
        with self.assertRaisesRegex(ValueError, 'signed canonical Pact'):
            self.check_broker(receipt)

    def test_run_identity_and_same_attempt_are_required(self):
        artifact = {'id': 711, 'size_in_bytes': 66, 'name': 'transaction-compat-broker-verify-3',
                    'expired': False, 'digest': 'sha256:' + '7' * 64}
        run = {'id': 5, 'head_sha': CONTROL, 'path': BROKER['VERIFY_WORKFLOW_PATH'], 'event': 'workflow_dispatch',
               'head_branch': 'main', 'run_attempt': 3, 'status': 'completed', 'conclusion': 'success',
               'head_repository': {'full_name': REPO}, 'repository': {'full_name': REPO}}
        jobs = {'total_count': 1, 'jobs': [{'name': 'qualify', 'head_sha': CONTROL, 'run_attempt': 3,
                                           'status': 'completed', 'conclusion': 'success'}]}
        api = {'actions/runs/5': run, 'actions/runs/5/attempts/3/jobs?per_page=100': jobs,
               'actions/runs/5/artifacts?per_page=100': {'total_count': 1, 'artifacts': [artifact]}}

        def locate():
            return MODULE['prior_artifacts'](5, CONTROL, BROKER['VERIFY_WORKFLOW_PATH'], {'qualify'},
                                             {'evidence': 'transaction-compat-broker-verify'},
                                             fetch=lambda path: json.dumps(api[path]))

        self.assertEqual(locate(), (3, {'evidence': artifact}))
        artifact['name'] = 'transaction-compat-broker-preflight-3'
        with self.assertRaisesRegex(ValueError, 'missing or duplicate exact prior artifact'):
            locate()
        jobs['jobs'][0]['run_attempt'] = 2
        with self.assertRaisesRegex(ValueError, 'same prior run attempt'):
            locate()
        run['path'] = OCI['ENTRY_POINT']
        with self.assertRaisesRegex(ValueError, 'exact protected-main workflow'):
            locate()

    def archive(self, name='plan.json', *, link=False):
        buffer = io.BytesIO()
        member = zipfile.ZipInfo(name)
        member.external_attr = (stat.S_IFLNK | 0o777) << 16 if link else 0
        with zipfile.ZipFile(buffer, 'w') as archive:
            archive.writestr(member, '{}')
        data = buffer.getvalue()
        item = {'size_in_bytes': len(data), 'digest': f'sha256:{hashlib.sha256(data).hexdigest()}'}
        return item, lambda _, destination: destination.write_bytes(data)

    def test_artifact_unpack_rejects_tampering_links_and_nonliteral_members(self):
        item, fetch = self.archive()
        MODULE['unpack'](item, self.directory, {'plan.json': 20}, fetch=fetch)
        self.assertEqual((self.directory / 'plan.json').read_text(), '{}')
        for index, (fixture, reason) in enumerate((
            (self.archive('../plan.json'), 'unexpected file set'),
            (self.archive(link=True), 'oversized or nonregular'),
            ((item | {'digest': 'sha256:' + '0' * 64}, fetch), 'GitHub size and digest'),
        )):
            with self.subTest(reason=reason):
                directory = self.directory / str(index)
                directory.mkdir()
                with self.assertRaisesRegex(ValueError, reason):
                    MODULE['unpack'](fixture[0], directory, {'plan.json': 20}, fetch=fixture[1])

    def test_oci_identity_rejects_changed_plan_or_manifest_digest(self):
        expected = {'lane': 'legacy', 'source': {'source': LEGACY}, 'inventory': 'legacy-resolution-only',
                    'control': CONTROL, 'image_run_attempt': 4}
        plan_bytes = json.dumps(expected).encode()
        (self.directory / 'plan.json').write_bytes(plan_bytes)
        (self.directory / 'worker.oci.tar').write_bytes(b'tiny-archive')
        manifest = 'sha256:' + '8' * 64
        identity = expected | {'manifest_digest': manifest, 'archive_sha256': OCI['sha256'](b'tiny-archive'),
                               'plan_sha256': OCI['sha256'](plan_bytes), 'platform': 'linux/arm64'}
        path = self.directory / 'identity.json'
        path.write_text(json.dumps(identity))

        def verify_archive(archive, labels):
            self.assertEqual(archive, self.directory / 'worker.oci.tar')
            self.assertEqual(labels['org.opencontainers.image.revision'], LEGACY)
            self.assertEqual(labels['io.openbank.compatibility.plan.sha256'], OCI['sha256'](plan_bytes))
            return manifest

        with patch.dict(OCI, {'verify_archive': verify_archive}):
            self.assertEqual(MODULE['verify_oci'](self.directory, expected)['manifest_digest'], manifest)
            with self.assertRaisesRegex(ValueError, 'OCI plan differs'):
                MODULE['verify_oci'](self.directory, expected | {'image_run_attempt': 3})
            path.write_text(json.dumps(identity | {'manifest_digest': 'sha256:' + '7' * 64}))
            with self.assertRaisesRegex(ValueError, 'OCI identity does not match'):
                MODULE['verify_oci'](self.directory, expected)

    def test_full_fixture_binds_distinct_oci_and_broker_runs_and_stays_unpublished(self):
        expected_manifest = {'legacy': 'sha256:' + '9' * 64, 'candidate': 'sha256:' + '8' * 64}
        image_items = {lane: {'id': index + 10, 'digest': 'sha256:' + source[0] * 64}
                       for index, (lane, source) in enumerate(SOURCES.items())}

        def prior(run, *_):
            choices = {102: (3, image_items), 103: (4, {'broker': {'digest': 'sha256:' + '7' * 64}})}
            return choices[run]

        def unpack(_, directory, names):
            if 'transaction-compat-broker-evidence.json' in names:
                (directory / 'transaction-compat-broker-evidence.json').write_text(json.dumps(self.receipt))

        def oci(directory, expected):
            self.assertEqual(directory.name, f'image-{expected["lane"]}')
            self.assertEqual(expected['image_run_attempt'], 3)
            return {'manifest_digest': expected_manifest[expected['lane']]}

        with patch.dict(GLOBALS, {'prior_artifacts': prior, 'unpack': unpack, 'verify_oci': oci}), patch.dict(BROKER, {
            'locate_artifacts': lambda *_: self.handoffs, 'artifact_files': lambda _: {},
            'verify_handoff': lambda _, lane, files, __: (files.update(self.pacts[lane]) or self.verified[lane]),
            'provider_pins': lambda *_: PINS,
        }), patch.dict(MODULE['HANDOFF'], {'reviewed_keyring': lambda *_: None}), patch.dict(
            OCI['read_plan'].__globals__, {'git': lambda *_: b'reviewed recipe'},
        ):
            result = MODULE['preflight'](CONTROL, 102, 103, self.directory)
        self.assertFalse(result['publication_ready'])
        self.assertFalse(result['published'])
        self.assertEqual(result['broker_attempt'], 4)
        self.assertEqual({lane: image['manifest_digest'] for lane, image in result['images'].items()}, expected_manifest)

    def test_workflow_does_not_get_any_publisher_credentials(self):
        content = (ROOT / MODULE['ENTRY_POINT']).read_text()
        workflow = yaml.safe_load(content)
        self.assertEqual(workflow['permissions'], {'contents': 'read', 'actions': 'read'})
        self.assertEqual(set(workflow.get('on', workflow.get(True))['workflow_dispatch']['inputs']),
                         {'oci_run', 'broker_run'})
        for forbidden in ('id-token:', 'packages:', 'secrets.', 'aws-actions', 'PACT_BROKER_', 'docker login'):
            self.assertNotIn(forbidden, content)


if __name__ == '__main__':
    unittest.main()
