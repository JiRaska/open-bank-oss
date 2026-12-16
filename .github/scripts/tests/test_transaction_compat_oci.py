#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0

import hashlib
import io
import json
from pathlib import Path
import runpy
import tarfile
import tempfile
import unittest
from unittest.mock import patch

import yaml

ROOT = Path(__file__).resolve().parents[3]
MODULE = runpy.run_path(str(ROOT / '.github/scripts/transaction-compat-oci.py'))
GLOBALS = MODULE['read_plan'].__globals__
CONTROL, LEGACY, CANDIDATE = (value * 40 for value in 'abc')


class OciProducerTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.archive = Path(temporary.name) / 'worker.oci.tar'
        self.runtime = {'legacy': LEGACY, 'candidate': CANDIDATE}
        self.receipts = {
            lane: {'control': CONTROL, 'lane': lane, 'source': source, 'publication_ready': False,
                   'deployment_performed': False, 'pact': {'runtime_parent': source}}
            for lane, source in self.runtime.items()
        }
        self.artifacts = {lane: {'digest': 'sha256:' + source[0] * 64} for lane, source in self.runtime.items()}
        self.env = {'GITHUB_SHA': CONTROL, 'GITHUB_WORKFLOW_SHA': CONTROL, 'GITHUB_EVENT_NAME': 'workflow_dispatch',
                    'GITHUB_REF': 'refs/heads/main', 'GITHUB_REPOSITORY': MODULE['REPO'],
                    'GITHUB_SERVER_URL': 'https://github.com', 'GITHUB_RUN_ID': '14', 'GITHUB_RUN_ATTEMPT': '2',
                    'GITHUB_WORKFLOW_REF': f'{MODULE["REPO"]}/{MODULE["ENTRY_POINT"]}@refs/heads/main'}

    def plan(self, lane):
        with patch.dict(GLOBALS, {'git': lambda *_: b'reviewed recipe'}):
            return MODULE['read_plan'](CONTROL, lane, 9, self.receipts, self.artifacts, self.env)

    def test_exact_lanes_have_distinct_runtime_and_keep_control_separate(self):
        for lane, source in self.runtime.items():
            with self.subTest(lane=lane):
                plan = self.plan(lane)
                self.assertEqual(plan['source']['source'], source)
                self.assertEqual(plan['control'], CONTROL)
                self.assertEqual(plan['image_run_attempt'], 2)
                self.assertEqual(plan['handoff_archives'], {key: value['digest'] for key, value in self.artifacts.items()})
                self.assertFalse(plan['broker_qualified'])
                self.assertFalse(plan['published'])
                self.assertFalse(plan['deployment_performed'])
        self.assertEqual(self.plan('legacy')['inventory'], 'legacy-resolution-only')
        self.assertEqual(self.plan('candidate')['inventory'], 'packaged-library-verified')
        self.assertEqual(MODULE['BUILD_TASKS']['legacy'], ('quarkusBuild', 'cyclonedxBom'))
        self.assertEqual(MODULE['BUILD_TASKS']['candidate'], ('verifyPackagedLibrarySbom',))

    def test_rejects_missing_lane_and_wrong_receipt_binding(self):
        self.receipts['candidate']['control'] = CANDIDATE
        with self.assertRaisesRegex(ValueError, 'incompatible source'):
            self.plan('candidate')
        del self.receipts['candidate']
        with self.assertRaisesRegex(ValueError, 'both fixed worker'):
            self.plan('legacy')

    def test_control_rejects_wrong_repository_ref_event_or_workflow(self):
        with patch.dict(GLOBALS, {'git': lambda *_: CONTROL.encode()}):
            self.assertEqual(MODULE['control_identity'](self.env), CONTROL)
            for key in ('GITHUB_REF', 'GITHUB_EVENT_NAME', 'GITHUB_REPOSITORY', 'GITHUB_WORKFLOW_REF',
                        'GITHUB_WORKFLOW_SHA'):
                with self.subTest(key=key):
                    with self.assertRaisesRegex(ValueError, 'fixed protected-main'):
                        MODULE['control_identity'](self.env | {key: 'invalid'})

    def write_archive(self, labels, *, arch='arm64', bad_blob=False, extra=None, second_descriptor=False):
        files = {}

        def pack(value):
            return json.dumps(value, separators=(',', ':')).encode()

        def blob(data, media_type):
            digest = hashlib.sha256(data).hexdigest()
            files[f'blobs/sha256/{digest}'] = data
            return {'digest': f'sha256:{digest}', 'size': len(data), 'mediaType': media_type}

        config = blob(pack({'architecture': arch, 'os': 'linux', 'config': {'Labels': labels}}), MODULE['CONFIG'])
        layer = blob(b'layer', MODULE['LAYER'])
        manifest = blob(pack({'schemaVersion': 2, 'mediaType': MODULE['MANIFEST'], 'config': config,
                              'layers': [layer]}), MODULE['MANIFEST'])
        files['oci-layout'] = pack({'imageLayoutVersion': '1.0.0'})
        files['index.json'] = pack({'schemaVersion': 2, 'manifests': [manifest] * (2 if second_descriptor else 1)})
        if bad_blob:
            files[f'blobs/sha256/{layer["digest"][7:]}'] = b'other'
        if extra:
            files[extra] = b'extra'
        with tarfile.open(self.archive, 'w:') as archive:
            for name, data in files.items():
                member = tarfile.TarInfo(name)
                member.size = len(data)
                archive.addfile(member, io.BytesIO(data))
        return manifest['digest']

    def test_validates_each_lane_archive_and_rejects_cross_lane_plan(self):
        legacy = MODULE['labels'](self.plan('legacy'), b'exact legacy plan')
        candidate = MODULE['labels'](self.plan('candidate'), b'exact candidate plan')
        for labels in (legacy, candidate):
            expected = self.write_archive(labels)
            self.assertEqual(MODULE['verify_archive'](self.archive, labels), expected)
        with self.assertRaisesRegex(ValueError, 'labels do not match'):
            MODULE['verify_archive'](self.archive, legacy)

    def test_rejects_corruption_or_extra_unreferenced_material(self):
        labels = MODULE['labels'](self.plan('legacy'), b'exact legacy plan')
        for options, message in (
            ({'bad_blob': True}, 'descriptor digest'),
            ({'arch': 'amd64'}, 'not linux/arm64'),
            ({'extra': '../../outside'}, 'unexpected path'),
            ({'extra': 'blobs/sha256/' + 'a' * 64}, 'unreferenced blobs'),
            ({'second_descriptor': True}, 'one OCI image descriptor'),
        ):
            with self.subTest(options=options):
                self.write_archive(labels, **options)
                with self.assertRaisesRegex(ValueError, message):
                    MODULE['verify_archive'](self.archive, labels)

    def test_workflow_has_fixed_lanes_with_no_registry_permissions(self):
        text = (ROOT / MODULE['ENTRY_POINT']).read_text()
        workflow = yaml.safe_load(text)
        job = workflow['jobs']['oci']
        self.assertEqual(workflow['permissions'], {'contents': 'read', 'actions': 'read'})
        self.assertEqual(job['strategy']['matrix'], {'lane': ['legacy', 'candidate']})
        self.assertEqual(job['runs-on'], 'ubuntu-24.04-arm')
        self.assertIn("github.ref == 'refs/heads/main'", job['if'])
        for forbidden in ('id-token:', 'packages:', 'secrets.', 'aws-actions', 'docker login', ' --push'):
            self.assertNotIn(forbidden, text)


if __name__ == '__main__':
    unittest.main()
