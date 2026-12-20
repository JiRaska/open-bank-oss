#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Private PoC: scan missing running-image digests once per OCI platform.

Reads Kubernetes API JSON (either directly or from saved, private snapshots) and
an existing findings export. Produces a separate, owner-only evidence file for
merging into the restricted runtime inventory; never publishes CVE details.
Registry credentials follow the existing private Docker/credential-helper config.
"""
from __future__ import annotations

import argparse
import concurrent.futures
import fcntl
import gzip
import hashlib
import json
import os
import re
import subprocess
import tempfile
from collections import Counter
from datetime import datetime, timezone, timedelta
from pathlib import Path

DIGEST = re.compile(r"sha256:[0-9a-f]{64}$")
REFERENCE = re.compile(r"([^\s@]+)@(sha256:[0-9a-f]{64})$")
EXCLUDED = {"arc-runners", "kube-node-lease"}


class EvidenceError(Exception):
    """The scan does not prove which runtime bytes were inspected."""


def utc_now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def run(command, timeout=600):
    result = subprocess.run(command, capture_output=True, timeout=timeout, check=False)
    if result.returncode:
        # Tool stderr may contain credentials, private registry references or findings.
        raise EvidenceError(f"{command[0]} failed with status {result.returncode}")
    return result.stdout


def runtime_ref(value):
    value = (value or "").split("://")[-1]
    match = REFERENCE.fullmatch(value)
    return match.group(0) if match else None


def candidate_counts(pods, nodes, findings):
    # The existing report already proves a digest match only where its immutable
    # artifact digest and scan timestamp are present. A tag is never a substitute.
    covered = {item["image"][3] for item in findings["images"]
               if DIGEST.fullmatch(item["image"][3] or "") and item.get("reportUpdatedAt")}
    counts = Counter()
    unknown = 0
    for ref, platform, _workload in running_instances(pods, nodes):
        if not ref or not platform:
            unknown += 1
        elif ref.rsplit("@", 1)[1] not in covered:
            counts[(ref, platform)] += 1
    return counts, unknown


def verified_manifest(ref):
    """Fetch exact manifest bytes and verify the digest ourselves, including CLI newline handling."""
    expected = ref.rsplit("@", 1)[1]
    raw = run(["crane", "manifest", ref], timeout=60)
    alternatives = (raw, raw[:-1]) if raw.endswith(b"\n") else (raw,)
    for payload in alternatives:
        if "sha256:" + hashlib.sha256(payload).hexdigest() == expected:
            try:
                manifest = json.loads(payload)
            except json.JSONDecodeError as exc:
                raise EvidenceError("registry manifest is invalid JSON") from exc
            if isinstance(manifest, dict):
                return manifest
    raise EvidenceError("registry manifest digest does not match the runtime reference")


def resolve_manifest(ref, platform):
    manifest = verified_manifest(ref)
    selected = ref
    if "manifests" in manifest:
        os_name, architecture = platform
        candidates = [m for m in manifest["manifests"]
                      if m.get("platform", {}).get("os") == os_name
                      and m.get("platform", {}).get("architecture") == architecture]
        if len(candidates) != 1:
            raise EvidenceError("OCI index has no unique child for the running platform")
        digest = candidates[0].get("digest", "")
        if not DIGEST.fullmatch(digest):
            raise EvidenceError("OCI index child digest is invalid")
        selected = ref.rsplit("@", 1)[0] + "@" + digest
        manifest = verified_manifest(selected)
    config = manifest.get("config", {}).get("digest", "")
    if not DIGEST.fullmatch(config) or "layers" not in manifest or "manifests" in manifest:
        raise EvidenceError("resolved artifact is not a concrete container image")
    return selected, config


def scan(ref, platform, instances, cache_dir, java_preloaded):
    selected, config = resolve_manifest(ref, platform)
    with tempfile.TemporaryDirectory(prefix="runtime-digest-scan-") as temp:
        out = Path(temp) / "scan.json"
        command = ["trivy", "--cache-dir", str(cache_dir), "image", "--cache-backend", "memory",
                   "--image-src", "remote", "--platform", "/".join(platform), "--scanners", "vuln",
                   "--severity", "UNKNOWN,LOW,MEDIUM,HIGH,CRITICAL", "--skip-db-update",
                   "--format", "json", "--output", str(out)]
        if java_preloaded:
            command.append("--skip-java-db-update")
        run(command + [selected], timeout=900)
        result = json.loads(out.read_bytes())
    metadata = result.get("Metadata") or {}
    if result.get("ArtifactType") != "container_image" or metadata.get("ImageID") != config:
        raise EvidenceError("scanner image config identity does not match the verified manifest")
    # Trivy reports the exact scanned repository digest. Config equality alone is
    # insufficient evidence where different manifests share a config descriptor.
    selected_digest = selected.rsplit("@", 1)[1]
    if not any(item.endswith("@" + selected_digest) for item in (metadata.get("RepoDigests") or [])):
        raise EvidenceError("scanner did not attest the resolved repository digest")
    # Store only the evidence needed by the inventory. Raw Trivy metadata can
    # contain image config environment variables and unrelated private details.
    fields = ("VulnerabilityID", "PkgName", "Severity", "CVSS", "FixedVersion", "Title")
    report = {"Results": [{"Vulnerabilities": [{key: vuln[key] for key in fields if key in vuln}
                                                 for vuln in component.get("Vulnerabilities") or []]}
                          for component in result.get("Results") or []]}
    return {"runtimeRef": ref, "platform": "/".join(platform), "instances": instances,
            "scannedRef": selected, "configDigest": config, "scannedAt": utc_now(),
            "report": report}


def running_instances(pods, nodes):
    platforms = {node["metadata"]["name"]: (node["status"]["nodeInfo"]["operatingSystem"],
                                               node["status"]["nodeInfo"]["architecture"])
                 for node in nodes}
    for pod in pods:
        metadata = pod["metadata"]
        if metadata.get("namespace") in EXCLUDED:
            continue
        owner = next((o for o in metadata.get("ownerReferences", []) if o.get("controller")), {})
        kind, name = (owner["kind"], owner["name"]) if owner.get("kind") in {
            "ReplicaSet", "ReplicationController", "DaemonSet", "StatefulSet", "Job"
        } else ("Pod", metadata["name"])
        platform = platforms.get(pod.get("spec", {}).get("nodeName"))
        for key in ("containerStatuses", "initContainerStatuses", "ephemeralContainerStatuses"):
            for container in pod.get("status", {}).get(key, []):
                if "running" in container.get("state", {}):
                    yield runtime_ref(container.get("imageID")), platform, (metadata["namespace"], kind, name, container["name"])


def timestamp(value):
    try:
        result = datetime.fromisoformat(value.replace("Z", "+00:00"))
        return result.astimezone(timezone.utc) if result.tzinfo else None
    except (AttributeError, ValueError):
        return None


def merged_findings(findings, verified, pods, nodes, *, live_inventory=False):
    """Append exact scan evidence to the same compact inventory schema.

    This is a private PoC snapshot, never a mutation of the running cluster. Existing
    reports are retained conservatively, so a stale finding may delay closure but
    an exact rescan cannot accidentally erase another workload's finding.
    """
    rows = {tuple(row): i for i, row in enumerate(findings["rows"])}
    all_ids = set(findings.get("allFindingIds", ())) | {row[0] for row in findings["rows"]}
    existing = {}
    for image in findings["images"]:
        digest = image["image"][3]
        scanned_at = timestamp(image.get("reportUpdatedAt"))
        if DIGEST.fullmatch(digest or "") and scanned_at:
            if digest not in existing or scanned_at > existing[digest]:
                existing[digest] = scanned_at
    supplemental = {}
    for evidence in verified:
        ref = evidence["runtimeRef"]
        registry, repository = ref.rsplit("@", 1)[0].split("/", 1)
        digest = ref.rsplit("@", 1)[1]
        identifiers = set()
        for result in evidence["report"].get("Results") or []:
            for vuln in result.get("Vulnerabilities") or []:
                cve = vuln["VulnerabilityID"]
                all_ids.add(cve)
                severity = vuln.get("Severity", "UNKNOWN").title()
                if severity not in {"Critical", "High", "Medium", "Unknown"}:
                    continue
                score = max((value.get("V3Score", 0) for value in (vuln.get("CVSS") or {}).values()), default=0) or None
                row = (cve, vuln.get("PkgName", ""), severity, score, vuln.get("FixedVersion", ""))
                identifiers.add(rows.setdefault(row, len(rows)))
                if vuln.get("Title"):
                    findings["titles"].setdefault(cve, vuln["Title"])
        ordered = sorted(identifiers)
        steps = [b - a for a, b in zip([0] + ordered, ordered, strict=False)]
        index = len(findings["images"])
        findings["images"].append({"image": [registry, repository, "", digest], "findings": steps,
                                    "reportUpdatedAt": evidence["scannedAt"], "proof": {
                                        "scannedRef": evidence["scannedRef"], "platform": evidence["platform"],
                                        "configDigest": evidence["configDigest"], "databaseUpdatedAt": evidence["databaseUpdatedAt"]}})
        supplemental[(ref, evidence["platform"])] = (index, timestamp(evidence["scannedAt"]))
    # Legacy report artifact digests omit platform. They remain conservative evidence
    # only in a homogeneous fleet; heterogeneous platforms need exact supplemental scans.
    platforms = {(n["status"]["nodeInfo"]["operatingSystem"], n["status"]["nodeInfo"]["architecture"]) for n in nodes}
    running = matched = unknown = 0
    times = []
    added_workloads = set()
    for ref, platform, (namespace, kind, name, container) in running_instances(pods, nodes):
        running += 1
        if not ref or not platform:
            unknown += 1
            continue
        supplemental_scan = supplemental.get((ref, "/".join(platform)))
        if supplemental_scan:
            index, when = supplemental_scan
            key = namespace, kind, name, index, container
            if key not in added_workloads:
                findings["workloads"].append(list(key))
                added_workloads.add(key)
        else:
            when = existing.get(ref.rsplit("@", 1)[1]) if len(platforms) == 1 else None
        if when:
            matched += 1
            times.append(when)
    base_time = timestamp(findings.get("baseObservedAt") or findings.get("generatedAt"))
    now = datetime.now(timezone.utc)
    fresh_base = base_time is not None and timedelta(0) <= now - base_time <= timedelta(hours=3)
    complete = running > 0 and matched == running and live_inventory and fresh_base
    findings["rows"] = list(rows)
    findings["allFindingIds"] = sorted(all_ids)
    findings["baseObservedAt"] = findings.get("baseObservedAt") or findings.get("generatedAt")
    findings["generatedAt"] = utc_now() if live_inventory and fresh_base else findings.get("baseObservedAt")
    findings["digestCoverage"] = {"running": running, "scanned": matched, "unknownDigest": unknown,
                                  "complete": complete, "oldestReportAt": min(times).strftime("%Y-%m-%dT%H:%M:%SZ") if complete else None,
                                  "liveInventory": live_inventory}
    return findings


def private_output(path, data):
    repository = Path(__file__).resolve().parents[2]
    destination = Path(path).resolve()
    if destination.is_relative_to(repository):
        relative = destination.relative_to(repository)
        ignored = subprocess.run(["git", "-C", str(repository), "check-ignore", "-q", "--", str(relative)],
                                 capture_output=True, check=False)
        if ignored.returncode != 0:
            raise EvidenceError("private scan evidence cannot be written to a tracked repository path")
    fd = os.open(destination, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as output:
        output.write(data)


def existing_json(path, command):
    return json.loads(Path(path).read_bytes() if path else run(command, timeout=180))["items"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pods", help="private kubectl get pods -A -o json snapshot")
    parser.add_argument("--nodes", help="private kubectl get nodes -o json snapshot")
    parser.add_argument("--findings", required=True, help="private runtime findings gzip export")
    parser.add_argument("--output", required=True, help="new private scan evidence JSON path")
    parser.add_argument("--merge-output", help="optional new private inventory gzip with the verified scans integrated")
    parser.add_argument("--registry", help="optional repository prefix filter for a small PoC")
    parser.add_argument("--cache-dir", type=Path, default=Path.home() / ".cache" / "openbank-runtime-trivy",
                        help="dedicated owner-only cache, never the shared default Trivy cache")
    parser.add_argument("--max-images", type=int, default=8, choices=range(1, 101), metavar="1..100")
    parser.add_argument("--workers", type=int, default=2, choices=range(1, 5), metavar="1..4")
    args = parser.parse_args()
    pods = existing_json(args.pods, ["kubectl", "get", "pods", "-A", "-o", "json"])
    nodes = existing_json(args.nodes, ["kubectl", "get", "nodes", "-o", "json"])
    findings = json.loads(gzip.decompress(Path(args.findings).read_bytes()))
    candidates, unknown = candidate_counts(pods, nodes, findings)
    candidates = [(ref, platform, count) for (ref, platform), count in candidates.most_common()
                  if not args.registry or ref.startswith(args.registry)]
    selected = candidates[:args.max_images]
    # Do not let another concurrent agent clear or replace the scanner database.
    # The lock also prevents two invocations with the same private cache from
    # updating a database while one batch is reading it.
    args.cache_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    if args.cache_dir.stat().st_mode & 0o077:
        raise EvidenceError("dedicated scan cache must be owner-only")
    verified = []
    failures = Counter()
    with (args.cache_dir / "batch.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        database_updated = None
        java_preloaded = False
        workers = args.workers
        if selected:
            trivy = ["trivy", "--cache-dir", str(args.cache_dir)]
            run(trivy + ["image", "--download-db-only", "--quiet"], timeout=300)
            if workers > 1:
                try:
                    run(trivy + ["image", "--download-java-db-only", "--quiet"], timeout=600)
                    java_preloaded = True
                except (EvidenceError, subprocess.TimeoutExpired):
                    # No parallel Java DB writers after a failed warmup. Trivy can
                    # still fetch it lazily for individual JVM images, sequentially.
                    workers = 1
            version = json.loads(run(trivy + ["version", "--format", "json"], timeout=30))
            database = version.get("VulnerabilityDB") or {}
            updated = timestamp(database.get("UpdatedAt"))
            next_update = timestamp(database.get("NextUpdate"))
            if not updated or not next_update or next_update < datetime.now(timezone.utc):
                raise EvidenceError("vulnerability database freshness could not be established")
            database_updated = updated.strftime("%Y-%m-%dT%H:%M:%SZ")
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as executor:
            futures = [executor.submit(scan, *candidate, args.cache_dir, java_preloaded) for candidate in selected]
            for future in concurrent.futures.as_completed(futures):
                try:
                    result = future.result()
                    result["databaseUpdatedAt"] = database_updated
                    verified.append(result)
                except EvidenceError as exc:
                    failures[str(exc)] += 1
                except (subprocess.TimeoutExpired, OSError, ValueError):
                    failures["scan timed out or produced unusable evidence"] += 1
    failed = sum(failures.values())
    evidence = {"version": 1, "generatedAt": utc_now(), "unknownRuntimeIdentities": unknown,
                "candidateDigests": len(candidates), "attempted": len(selected), "failed": failed,
                "failureReasons": dict(failures),
                "scans": sorted(verified, key=lambda item: (item["runtimeRef"], item["platform"]))}
    private_output(args.output, json.dumps(evidence, separators=(",", ":")).encode())
    if args.merge_output:
        live_inventory = not args.pods and not args.nodes
        if live_inventory:
            # Re-observe current digests after scans; a rollout during the batch
            # cannot silently inherit coverage from the earlier pod inventory.
            pods = existing_json(None, ["kubectl", "get", "pods", "-A", "-o", "json"])
            nodes = existing_json(None, ["kubectl", "get", "nodes", "-o", "json"])
        merged = merged_findings(findings, verified, pods, nodes, live_inventory=live_inventory)
        private_output(args.merge_output, gzip.compress(json.dumps(merged, separators=(",", ":")).encode(), 9))
    print(f"runtime digest scans: {len(verified)}/{len(selected)} verified; {failed} failed; "
          f"{sum(item['instances'] for item in verified)} container instances represented")
    for reason, count in sorted(failures.items()):
        print(f"  {count}: {reason}")
    return 0 if not failed else 1


if __name__ == "__main__":
    raise SystemExit(main())
