#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Collect read-only Kubernetes topology evidence for ADR-0373 step 2."""

import argparse
import json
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


def query(context, namespace, *resource):
    response = subprocess.run(
        ["kubectl", "--context", context, "--namespace", namespace, "--request-timeout=8s",
         "get", *resource, "-o", "json"],
        capture_output=True, check=True, timeout=12,
    )
    return json.loads(response.stdout)


def collect(context, *, read=query):
    observations = {}
    for namespace, name in CLUSTERS.items():
        cluster = read(context, namespace, "cluster.postgresql.cnpg.io", name)
        pods = read(context, namespace, "pods", "-l", f"cnpg.io/cluster={name}")
        observations[namespace] = observe(cluster, pods)
    return {
        "scope": "ADR-0373 step 2 Kubernetes topology",
        "clusters": observations,
        "topology_ready": all(item["topology_ready"] for item in observations.values()),
        "remaining_readiness_evidence": [
            "PostgreSQL streaming state and lag for both standbys",
            "acknowledged Ledger write volume and latency baseline",
            "reviewed operator change approval",
        ],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--context", required=True, help="explicit read-only Kubernetes context")
    args = parser.parse_args()
    if not args.context.strip():
        parser.error("--context cannot be blank")
    try:
        evidence = collect(args.context)
    except (subprocess.SubprocessError, OSError, ValueError, KeyError, TypeError, AttributeError):
        print("Ledger quorum topology evidence unavailable", file=sys.stderr)
        return 1
    print(json.dumps(evidence, indent=2, sort_keys=True))
    return 0 if evidence["topology_ready"] else 2


if __name__ == "__main__":
    raise SystemExit(main())
