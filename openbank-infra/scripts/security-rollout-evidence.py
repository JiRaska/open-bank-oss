#!/usr/bin/env python3
"""Read-only evidence for a specific security promotion in a Kubernetes cluster.

Input and output may identify unpatched workloads. Keep both in private storage.
The scope is explicitly provided by the operator; it does not prove fleet-wide closure.
"""

import argparse
import datetime as dt
import json
import os
import re
import subprocess
from pathlib import Path

DIGEST = re.compile(r"sha256:[0-9a-f]{64}$")


def timestamp(value):
    if not isinstance(value, str):
        raise ValueError("required UTC timestamp missing")
    parsed = dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.utcoffset() != dt.timedelta(0):
        raise ValueError("timestamp must be UTC")
    return parsed


def digest(value):
    found = DIGEST.search(value or "")
    return found.group() if found else None


def owned_by(item, uid):
    return any(ref.get("uid") == uid and ref.get("controller") is True
               for ref in item["metadata"].get("ownerReferences", []))


def matching_report(report, namespace, replica_set, container, expected_digest):
    metadata = report.get("metadata", {})
    labels = metadata.get("labels", {})
    annotations = metadata.get("annotations", {})
    data = report.get("report", {})
    return (metadata.get("namespace") == namespace
            and labels.get("trivy-operator.resource.kind") == "ReplicaSet"
            and (labels.get("trivy-operator.resource.name")
                 or annotations.get("trivy-operator.resource.name")) == replica_set
            and labels.get("trivy-operator.container.name") == container
            and digest(data.get("artifact", {}).get("digest")) == expected_digest)


def evaluate(target, deployments, replica_sets, pods, reports, promoted, observed, cves):
    namespace, name, container = (target[key] for key in ("namespace", "deployment", "container"))
    expected = target["digest"]
    if not DIGEST.fullmatch(expected):
        raise ValueError("target must specify a sha256 digest")
    result = {"target": target, "expectedReplicas": 0, "verifiedReplicas": 0,
              "deploymentComplete": False, "scanComplete": False,
              "lastStartedAt": None, "lastScannedAt": None}
    matches = [item for item in deployments if item["metadata"].get("namespace") == namespace
               and item["metadata"].get("name") == name]
    if len(matches) != 1:
        return result
    deployment = matches[0]
    desired = deployment.get("spec", {}).get("replicas", 1)
    status = deployment.get("status", {})
    result["expectedReplicas"] = desired
    if (desired < 1 or status.get("observedGeneration") != deployment["metadata"].get("generation")
            or any(status.get(key) != desired for key in
                   ("replicas", "updatedReplicas", "readyReplicas", "availableReplicas"))):
        return result
    sets = {item["metadata"]["uid"]: item["metadata"]["name"] for item in replica_sets
            if owned_by(item, deployment["metadata"]["uid"])}
    active = [(pod, set_name) for pod in pods for uid, set_name in sets.items()
              if owned_by(pod, uid) and pod.get("status", {}).get("phase") not in ("Succeeded", "Failed")]
    if len(active) != desired:
        return result
    starts, scans = [], []
    for pod, set_name in active:
        if pod["metadata"].get("deletionTimestamp"):
            continue
        statuses = [value for value in pod.get("status", {}).get("containerStatuses", [])
                    if value.get("name") == container]
        if len(statuses) != 1:
            continue
        value = statuses[0]
        start = value.get("state", {}).get("running", {}).get("startedAt")
        if not value.get("ready") or digest(value.get("imageID")) != expected or not start:
            continue
        started = timestamp(start)
        if not promoted <= started <= observed:
            continue
        starts.append(started)
        candidates = [report["report"] for report in reports
                      if matching_report(report, namespace, set_name, container, expected)]
        fresh = []
        for candidate in candidates:
            if not candidate.get("updateTimestamp") or not isinstance(candidate.get("vulnerabilities"), list):
                continue
            scanned = timestamp(candidate["updateTimestamp"])
            if started <= scanned <= observed:
                fresh.append((scanned, candidate))
        if not fresh:
            continue
        latest = max(scanned for scanned, _ in fresh)
        # Conflicting equally recent reports fail closed. Every CVE being verified must be absent.
        if any(cves & {finding.get("vulnerabilityID") for finding in candidate["vulnerabilities"]}
               for scanned, candidate in fresh if scanned == latest):
            continue
        scans.append(latest)
    result["verifiedReplicas"] = len(scans)
    result["deploymentComplete"] = len(starts) == desired
    result["scanComplete"] = result["deploymentComplete"] and len(scans) == desired
    if result["deploymentComplete"]:
        result["lastStartedAt"] = max(starts).isoformat()
    if result["scanComplete"]:
        result["lastScannedAt"] = max(scans).isoformat()
    return result


def inventory(resource, namespaces):
    items = []
    for namespace in sorted(namespaces):
        data = json.loads(subprocess.check_output(["kubectl", "get", resource, "-n", namespace,
                                                   "-o", "json", "--request-timeout=60s"]))
        items.extend(data["items"])
    return items


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scope", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    scope = json.loads(args.scope.read_text())
    promoted = timestamp(scope["promotedAt"])
    targets, cves = scope["targets"], set(scope["cves"])
    if not targets or not cves or any(not re.fullmatch(r"CVE-\d{4}-\d{4,}", cve) for cve in cves):
        parser.error("explicit targets and CVE IDs are required")
    namespaces = {target["namespace"] for target in targets}
    if any(not isinstance(namespace, str) or not re.fullmatch(r"[a-z0-9]([-a-z0-9]*[a-z0-9])?", namespace)
           for namespace in namespaces):
        parser.error("explicit valid Kubernetes namespaces are required")
    resources = [inventory(resource, namespaces) for resource in
                 ("deployments", "replicasets", "pods", "vulnerabilityreports")]
    observed = dt.datetime.now(dt.timezone.utc)
    results = [evaluate(target, *resources, promoted, observed, cves) for target in targets]
    complete = all(result["scanComplete"] for result in results)
    evidence = {"schemaVersion": 1, "observedAt": observed.isoformat(), "promotedAt": promoted.isoformat(),
                "cves": sorted(cves), "targets": results, "verified": complete}
    milestones = scope.get("milestones", {})
    for key in ("published", "aware", "assessed", "mitigated", "fixAvailable", "artifactReady"):
        if key not in milestones:
            continue
        record = milestones[key]
        if not isinstance(record, dict) or not record.get("source"):
            parser.error(f"milestone {key} requires explicit evidence source")
        if timestamp(record.get("at")) > observed:
            parser.error(f"milestone {key} is after the observation")
    milestones["promoted"] = {"at": promoted.isoformat(), "source": "scope promotion record"}
    if all(result["deploymentComplete"] for result in results):
        milestones["running"] = {"at": max(result["lastStartedAt"] for result in results),
                                 "source": "all scoped ready containers and exact digests"}
    if complete:
        milestones["verified"] = {"at": max(result["lastScannedAt"] for result in results),
                                  "source": "fresh matching reports without specified CVEs"}
    evidence["milestones"] = milestones
    # Exclusive creation prevents accidentally replacing previous evidence.
    with os.fdopen(os.open(args.out, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as stream:
        json.dump(evidence, stream, indent=2)
        stream.write("\n")
    print(f"Verified targets: {sum(result['scanComplete'] for result in results)}/{len(results)}")
    return 0 if complete else 1


if __name__ == "__main__":
    raise SystemExit(main())
