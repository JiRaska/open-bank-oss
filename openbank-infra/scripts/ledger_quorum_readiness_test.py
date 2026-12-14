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
        self.assertIn("placement of the three instances across distinct zones", output["remaining_readiness_evidence"])
        self.assertIn("acknowledged Ledger write volume and latency baseline", output["remaining_readiness_evidence"])

    def replication_snapshot(self, *, sync="async", state="streaming"):
        instances = [
            {"pod": value, "isPrimary": index == 0, "isWalReceiverActive": index > 0, "replayPaused": False}
            for index, value in enumerate(self.pods["items"])
        ]
        instances[0]["replicationInfo"] = [
            {"applicationName": f"db-{index}", "state": state, "syncState": sync, "writeLag": "00:00:00",
             "flushLag": "00:00:00.250", "replayLag": "00:00:01.5" if index == 2 else None,
             "replayLsn": "sentinel-lsn"} for index in (2, 3)
        ]
        return {"ErrorList": None, "instanceStatus": {"items": instances}}

    def test_replication_collates_allowlisted_values_and_preserves_unknown_lag(self):
        snapshot = self.replication_snapshot(sync="quorum")
        result = MODULE["observe_replication"](snapshot, self.cluster, self.pods)
        self.assertTrue(result["both_standbys_streaming"])
        self.assertEqual(result["sync_state_counts"], {"async": 0, "potential": 0, "sync": 0, "quorum": 2})
        self.assertEqual(result["lag"]["flushLag"], {"observed_standbys": 2, "max_seconds": 0.25})
        self.assertEqual(result["lag"]["replayLag"], {"observed_standbys": 1, "max_seconds": 1.5})
        for identifier in ("sentinel-lsn", "db-", "node-"):
            self.assertNotIn(identifier, str(result))

    def test_replication_rejects_mismatched_primary_or_duplicate_connection(self):
        snapshot = self.replication_snapshot()
        self.cluster["status"]["currentPrimary"] = "db-2"
        self.assertEqual(MODULE["observe_replication"](snapshot, self.cluster, self.pods), {"available": False})
        self.cluster["status"]["currentPrimary"] = "db-1"
        connections = snapshot["instanceStatus"]["items"][0]["replicationInfo"]
        connections[1]["applicationName"] = "db-2"
        self.assertEqual(MODULE["observe_replication"](snapshot, self.cluster, self.pods), {"available": False})

    def test_non_streaming_status_does_not_pass_and_raw_sync_string_is_omitted(self):
        result = MODULE["observe_replication"](
            self.replication_snapshot(sync="untrusted-value", state="catchup"), self.cluster, self.pods,
        )
        self.assertFalse(result["both_standbys_streaming"])
        self.assertEqual(result["unknown_sync_state_standbys"], 2)
        self.assertNotIn("untrusted-value", str(result))
        self.assertEqual(MODULE["lag_seconds"]("1 day 01:00:00"), 90000)
        self.assertIsNone(MODULE["lag_seconds"]("-00:00:01"))

    def test_replication_query_uses_status_and_explicit_context(self):
        with patch("subprocess.run") as run:
            run.return_value.stdout = b'{}'
            MODULE["replication_query"]("fixture-context", "ledger", "ledger-db")
        self.assertEqual(run.call_args.args[0], [
            "kubectl", "cnpg", "status", "ledger-db", "--context", "fixture-context",
            "--namespace", "ledger", "--request-timeout=8s", "-o", "json",
        ])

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
