# SPDX-License-Identifier: Apache-2.0
import runpy
import unittest
from pathlib import Path
from unittest.mock import patch

MODULE = runpy.run_path(str(Path(__file__).with_name("ledger-quorum-readiness.py")))


def pod(index, node=None, *, terminating=False):
    return {
        "metadata": {"name": f"db-{index}", "deletionTimestamp": "now" if terminating else None},
        "spec": {"nodeName": node or f"node-{index}"},
        "status": {"phase": "Running", "conditions": [{"type": "Ready", "status": "True"}]},
    }


class LedgerQuorumReadinessTest(unittest.TestCase):
    def setUp(self):
        self.cluster = {"spec": {"instances": 3}, "status": {"currentPrimary": "db-1", "readyInstances": 3}}
        self.pods = {"items": [pod(1), pod(2), pod(3)]}

    def test_cluster_has_distinct_ready_nodes_and_reports_async(self):
        result = MODULE["observe"](self.cluster, self.pods)
        self.assertTrue(result["topology_ready"])
        self.assertFalse(result["required_synchronous_config_declared"])
        self.cluster["spec"]["postgresql"] = {"synchronous": MODULE["REQUIRED_SYNC"]}
        self.assertTrue(MODULE["observe"](self.cluster, self.pods)["required_synchronous_config_declared"])

    def test_rejects_colocated_terminating_or_missing_primary(self):
        for pods in ([pod(1), pod(2), pod(3, node="node-2")],
                     [pod(1), pod(2), pod(3, terminating=True)], [pod(4), pod(2), pod(3)]):
            with self.subTest(pods=pods):
                self.assertFalse(MODULE["observe"](self.cluster, {"items": pods})["topology_ready"])

    def test_both_clusters_are_required_and_unmeasured_preconditions_remain(self):
        def read(_, namespace, resource, *unused):
            if resource == "pods":
                return self.pods
            return self.cluster if namespace == "ledger" else {"spec": {"instances": 2}}

        output = MODULE["collect"]("fixture-context", read=read)
        self.assertFalse(output["topology_ready"])
        self.assertTrue(output["clusters"]["ledger"]["topology_ready"])
        self.assertIn("acknowledged Ledger write volume and latency baseline", output["remaining_readiness_evidence"])

    def test_invokes_only_resource_get_with_explicit_context(self):
        with patch("subprocess.run") as run:
            run.return_value.stdout = b'{}'
            MODULE["query"]("fixture-context", "ledger", "pods", "-l", "cnpg.io/cluster=ledger-db")
        self.assertEqual(run.call_args.args[0], [
            "kubectl", "--context", "fixture-context", "--namespace", "ledger", "--request-timeout=8s",
            "get", "pods", "-l", "cnpg.io/cluster=ledger-db", "-o", "json",
        ])


if __name__ == "__main__":
    unittest.main()
