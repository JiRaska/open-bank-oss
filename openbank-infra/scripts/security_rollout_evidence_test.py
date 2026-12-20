#!/usr/bin/env python3
import copy
import importlib.util
import pathlib
from unittest.mock import patch
import unittest

spec = importlib.util.spec_from_file_location('evidence', pathlib.Path(__file__).with_name('security-rollout-evidence.py'))
evidence = importlib.util.module_from_spec(spec)
spec.loader.exec_module(evidence)
DIGEST = 'sha256:' + 'a' * 64
CVE = 'CVE-2026-1234'


def owner(uid):
    return [{'uid': uid, 'controller': True}]


class RolloutEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.target = {'namespace': 'demo', 'deployment': 'api', 'container': 'app', 'digest': DIGEST}
        self.deployments = [{'metadata': {'namespace': 'demo', 'name': 'api', 'uid': 'd', 'generation': 2},
                             'spec': {'replicas': 2}, 'status': {'observedGeneration': 2, 'replicas': 2,
                             'updatedReplicas': 2, 'readyReplicas': 2, 'availableReplicas': 2}}]
        self.sets = [{'metadata': {'name': 'api-rs', 'uid': 'r', 'ownerReferences': owner('d')}}]
        pod = {'metadata': {'ownerReferences': owner('r')}, 'status': {'phase': 'Running',
               'containerStatuses': [{'name': 'app', 'ready': True, 'imageID': 'docker@' + DIGEST,
               'state': {'running': {'startedAt': '2026-12-20T01:01:00Z'}}}]}}
        self.pods = [copy.deepcopy(pod), copy.deepcopy(pod)]
        self.reports = [{'metadata': {'namespace': 'demo', 'labels': {
             'trivy-operator.resource.kind': 'ReplicaSet', 'trivy-operator.resource.name': 'api-rs',
             'trivy-operator.container.name': 'app'}}, 'report': {'artifact': {'digest': DIGEST},
             'updateTimestamp': '2026-12-20T01:02:00Z', 'vulnerabilities': []}}]

    def run_evaluation(self):
        return evidence.evaluate(self.target, self.deployments, self.sets, self.pods, self.reports,
                                 evidence.timestamp('2026-12-20T01:00:00Z'),
                                 evidence.timestamp('2026-12-20T01:03:00Z'), {CVE})

    def test_inventory_reads_only_requested_namespaces(self):
        with patch.object(evidence.subprocess, 'check_output', return_value=b'{"items": [{}]}') as get:
            self.assertEqual(len(evidence.inventory('pods', {'demo', 'another'})), 2)
        self.assertEqual([call.args[0][4] for call in get.call_args_list], ['another', 'demo'])
        self.assertTrue(all('-A' not in call.args[0] for call in get.call_args_list))

    def test_complete(self):
        result = self.run_evaluation()
        self.assertTrue(result['scanComplete'])
        self.assertEqual(result['verifiedReplicas'], 2)
        self.assertEqual(result['lastScannedAt'], '2026-12-20T01:02:00+00:00')

    def test_old_digest(self):
        self.pods[0]['status']['containerStatuses'][0]['imageID'] = 'sha256:' + 'b' * 64
        self.assertFalse(self.run_evaluation()['deploymentComplete'])

    def test_missing_replica(self):
        self.pods.pop()
        self.assertFalse(self.run_evaluation()['scanComplete'])

    def test_stale_report(self):
        self.reports[0]['report']['updateTimestamp'] = '2026-12-20T01:00:00Z'
        self.assertFalse(self.run_evaluation()['scanComplete'])

    def test_missing_report(self):
        self.reports.clear()
        self.assertFalse(self.run_evaluation()['scanComplete'])

    def test_still_vulnerable(self):
        self.reports[0]['report']['vulnerabilities'] = [{'vulnerabilityID': CVE}]
        self.assertFalse(self.run_evaluation()['scanComplete'])

    def test_unrelated_report(self):
        self.reports[0]['metadata']['labels']['trivy-operator.resource.name'] = 'different-rs'
        self.assertFalse(self.run_evaluation()['scanComplete'])

    def test_stale_deployment(self):
        self.deployments[0]['status']['observedGeneration'] = 1
        self.assertFalse(self.run_evaluation()['scanComplete'])

    def test_terminating_replica(self):
        self.pods[0]['metadata']['deletionTimestamp'] = '2026-12-20T01:02:00Z'
        self.assertFalse(self.run_evaluation()['scanComplete'])


if __name__ == '__main__':
    unittest.main()
