#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Collect read-only Kubernetes topology evidence for ADR-0373 step 2."""

import argparse
import json
import re
import subprocess
import sys

CLUSTERS = {
    "ledger": "ledger-db",
    "ledger-pension-co": "ledger-pension-co-db",
}
REQUIRED_SYNC = {"method": "any", "number": 1, "dataDurability": "required"}


def observe(cluster, pods):
    spec, status = cluster["spec"], cluster.get("status", {})
    ready_nodes = {}
    ready_primary = status.get("currentPrimary")
    for pod in pods["items"]:
        metadata = pod["metadata"]
        pod_status = pod.get("status", {})
        conditions = pod_status.get("conditions", [])
        node = pod["spec"].get("nodeName")
        if (not metadata.get("deletionTimestamp") and node and pod_status.get("phase") == "Running"
                and any(c.get("type") == "Ready" and c.get("status") == "True" for c in conditions)):
            ready_nodes[metadata["name"]] = node
    synchronous = spec.get("postgresql", {}).get("synchronous")
    return {
        "desired_instances": spec.get("instances"),
        "cnpg_ready_instances": status.get("readyInstances"),
        "ready_pods": len(ready_nodes),
        "distinct_ready_nodes": len(set(ready_nodes.values())),
        "primary_is_ready": ready_primary in ready_nodes,
        "required_synchronous_config_declared": synchronous is not None
        and all(synchronous.get(k) == v for k, v in REQUIRED_SYNC.items()),
        "topology_ready": spec.get("instances") == status.get("readyInstances") == len(ready_nodes)
        == len(pods["items"]) == len(set(ready_nodes.values())) == 3 and ready_primary in ready_nodes,
    }


LAG = re.compile(r"(?:(\d+) days? )?(\d+):([0-5]\d):([0-5]\d)(\.\d{1,6})?")
SYNC_STATES = ("async", "potential", "sync", "quorum")


def lag_seconds(value):
    match = LAG.fullmatch(value) if isinstance(value, str) else None
    if match is None:
        return None
    days, hours, minutes, seconds, fraction = match.groups()
    return int(days or 0) * 86400 + int(hours) * 3600 + int(minutes) * 60 + int(seconds) + float(fraction or 0)


def observe_replication(snapshot, cluster, pods):
    rows = snapshot["instanceStatus"]["items"]
    expected_pods = {pod["metadata"]["name"] for pod in pods["items"]}
    instance_pods = {row["pod"]["metadata"]["name"] for row in rows}
    primaries = [row for row in rows if row.get("isPrimary") is True]
    if (snapshot.get("ErrorList") or len(primaries) != 1
            or len(rows) != len(instance_pods) or instance_pods != expected_pods):
        return {"available": False}
    primary = primaries[0]
    primary_name = primary["pod"]["metadata"]["name"]
    if primary_name != cluster.get("status", {}).get("currentPrimary"):
        return {"available": False}
    standbys = [row for row in rows if row.get("isPrimary") is False]
    connections = primary.get("replicationInfo") or []
    standby_names = {row["pod"]["metadata"]["name"] for row in standbys}
    connected_names = {row["applicationName"] for row in connections}
    if (len(standbys) != 2 or len(connections) != 2 or connected_names != standby_names):
        return {"available": False}
    sync_states = {state: sum(row.get("syncState") == state for row in connections) for state in SYNC_STATES}
    unknown_sync_states = len(connections) - sum(sync_states.values())
    lag = {}
    for field in ("writeLag", "flushLag", "replayLag"):
        values = [lag_seconds(row.get(field)) for row in connections]
        known = [value for value in values if value is not None]
        lag[field] = {"observed_standbys": len(known), "max_seconds": max(known, default=None)}
    streaming = sum(row.get("state") == "streaming" for row in connections)
    receiving = sum(row.get("isWalReceiverActive") is True and row.get("replayPaused") is False for row in standbys)
    return {
        "available": True,
        "streaming_standbys": streaming,
        "standbys_receiving_with_replay_unpaused": receiving,
        "sync_state_counts": sync_states,
        "unknown_sync_state_standbys": unknown_sync_states,
        "lag": lag,
        "both_standbys_streaming": streaming == receiving == 2,
    }


def replication_query(context, namespace, name):
    response = subprocess.run(
        ["kubectl", "cnpg", "status", name, "--context", context, "--namespace", namespace,
         "--request-timeout=8s", "-o", "json"],
        capture_output=True, check=True, timeout=20,
    )
    return json.loads(response.stdout)


def query(context, namespace, *resource):
    response = subprocess.run(
        ["kubectl", "--context", context, "--namespace", namespace, "--request-timeout=8s",
         "get", *resource, "-o", "json"],
        capture_output=True, check=True, timeout=12,
    )
    return json.loads(response.stdout)


def collect(context, *, read=query, read_replication=None):
    observations = {}
    for namespace, name in CLUSTERS.items():
        cluster = read(context, namespace, "cluster.postgresql.cnpg.io", name)
        pods = read(context, namespace, "pods", "-l", f"cnpg.io/cluster={name}")
        observations[namespace] = observe(cluster, pods)
        if read_replication is not None:
            try:
                observations[namespace]["replication"] = observe_replication(
                    read_replication(context, namespace, name), cluster, pods,
                )
            except (subprocess.SubprocessError, OSError, ValueError, KeyError, TypeError, AttributeError):
                observations[namespace]["replication"] = {"available": False}
    evidence = {
        "scope": "ADR-0373 step 2 Kubernetes topology",
        "clusters": observations,
        "topology_ready": all(item["topology_ready"] for item in observations.values()),
        "remaining_readiness_evidence": [
            "placement of the three instances across distinct zones",
            "sustained PostgreSQL streaming and acceptable lag under representative load",
            "acknowledged Ledger write volume and latency baseline",
            "reviewed operator change approval",
        ],
    }
    if read_replication is not None:
        evidence["replication_streaming_observed"] = all(
            item["replication"].get("both_standbys_streaming", False) for item in observations.values()
        )
    return evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--context", required=True, help="explicit read-only Kubernetes context")
    parser.add_argument("--include-replication", action="store_true", help="read the current CNPG replication snapshot")
    args = parser.parse_args()
    if not args.context.strip():
        parser.error("--context cannot be blank")
    try:
        evidence = collect(args.context, read_replication=replication_query if args.include_replication else None)
    except (subprocess.SubprocessError, OSError, ValueError, KeyError, TypeError, AttributeError):
        print("Ledger quorum topology evidence unavailable", file=sys.stderr)
        return 1
    print(json.dumps(evidence, indent=2, sort_keys=True))
    if args.include_replication and not all(item["replication"]["available"] for item in evidence["clusters"].values()):
        return 1
    return 0 if evidence["topology_ready"] and evidence.get("replication_streaming_observed", True) else 2


if __name__ == "__main__":
    raise SystemExit(main())
