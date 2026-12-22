#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import importlib.util
import json
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location('receipt', Path(__file__).with_name('platform-scan-receipt.py'))
receipt = importlib.util.module_from_spec(spec)
spec.loader.exec_module(receipt)
DIGEST = 'sha256:' + 'a' * 64
REF = 'registry.example/openbank-pyrra@' + DIGEST
ENV = {'GITHUB_SHA': 'b' * 40, 'GITHUB_REF': 'refs/heads/main', 'GITHUB_REPOSITORY': 'owner/repo',
       'GITHUB_EVENT_NAME': 'workflow_dispatch', 'GITHUB_RUN_ID': '111', 'GITHUB_RUN_NUMBER': '12', 'GITHUB_RUN_ATTEMPT': '2',
       'GITHUB_WORKFLOW_REF': 'owner/repo/.github/workflows/platform-images.yml@refs/heads/main', 'GITHUB_WORKFLOW_SHA': 'b' * 40}
SCANNER = {'Version': '0.72.0', 'VulnerabilityDB': {'Version': 2, 'UpdatedAt': 'fixture', 'internal': 'not disclosed'}}


def report(*findings, **changes):
    value = {'ArtifactType': 'container_image', 'ArtifactName': REF,
             'Metadata': {'RepoDigests': [REF]}, 'Results': [{'Target': 'internal-package-path', 'Vulnerabilities': list(findings)}]}
    value.update(changes)
    return json.dumps(value).encode()


class ReceiptTests(unittest.TestCase):
    def build(self, raw, ignore=None, **kw):
        return receipt.build_receipt(raw, kw.get('scanner', SCANNER), kw.get('ref', REF), kw.get('platform', 'linux/arm64'), kw.get('env', ENV), ignore)

    def test_digest_source_generation_and_full_scan_counts_bound(self):
        raw = report({'Severity': 'HIGH', 'FixedVersion': '1.2.3', 'VulnerabilityID': 'CVE-fixture'},
                     {'Severity': 'CRITICAL', 'FixedVersion': ''}, {'Severity': 'MEDIUM', 'FixedVersion': '1.0'})
        value = self.build(raw)
        self.assertEqual(value['imageDigest'], DIGEST)
        self.assertEqual(value['sourceSha'], ENV['GITHUB_SHA'])
        self.assertEqual((value['runId'], value['runNumber'], value['attempt']), (111, 12, 2))
        self.assertEqual(value['reportSha256'], receipt.sha256(raw))
        self.assertEqual(value['counts']['HIGH']['fixable'], 1)
        self.assertEqual(value['counts']['CRITICAL']['unfixed'], 1)
        self.assertEqual(value['gate']['status'], 'passed')
        self.assertIsNone(value['gate']['ignoreFileSha256'])
        encoded = receipt.canonical_json(value)
        self.assertNotIn(b'registry.example', encoded)
        self.assertNotIn(b'CVE-fixture', encoded)
        self.assertNotIn(b'internal-package-path', encoded)
        self.assertNotIn(b'not disclosed', encoded)

    def test_raw_critical_requires_reviewed_exception_file(self):
        raw = report({'Severity': 'CRITICAL', 'FixedVersion': '1.0'})
        with self.assertRaisesRegex(ValueError, 'fixable CRITICAL'):
            self.build(raw)
        value = self.build(raw, ignore=b'reviewed exception')
        self.assertEqual(value['counts']['CRITICAL']['fixable'], 1)
        self.assertEqual(value['gate']['ignoreFileSha256'], receipt.sha256(b'reviewed exception'))

    def test_mismatch_and_empty_scan_rejected(self):
        for raw in (report(ArtifactName='other', Metadata={'RepoDigests': []}), report(Results=[]),
                    report(ArtifactType='filesystem'), report({'Severity': 'BAD', 'FixedVersion': ''})):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                self.build(raw)

    def test_requires_main_complete_identity_and_scanner(self):
        for kw in ({'env': ENV | {'GITHUB_REF': 'refs/heads/feature'}}, {'env': ENV | {'GITHUB_RUN_ID': '0'}},
                   {'env': ENV | {'GITHUB_WORKFLOW_REF': 'owner/repo/.github/workflows/other.yml@refs/heads/main'}},
                   {'env': ENV | {'GITHUB_WORKFLOW_SHA': 'c' * 40}},
                   {'platform': 'linux/amd64'}, {'ref': 'registry.example/openbank-pyrra:latest'}, {'scanner': {}}):
            with self.subTest(kw=kw), self.assertRaises(ValueError):
                self.build(report(), **kw)


if __name__ == '__main__':
    unittest.main()
