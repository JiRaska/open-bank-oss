#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""NetworkPolicy coverage KPI: which GitOps components carry the generated ingress policy.

WHY (ADR-0279 WS2 #17). The VPC CNI network-policy agent has no audit mode (runbook 0010):
a pod a policy selects is default-deny for that direction, a pod none select is fully
reachable. Coverage is therefore binary per workload and the only honest question is "how
much of the fleet is selected at all". Measured 2026-09-04: **59 of 73** components carry
the generator-owned `network-policies.yaml` ingress allow-list (ADR-0081); the 14 that do
not are baselined below with a reason each.

WHAT IT CHECKS (convention, fully decidable — not CNI semantics):
  * every component directory under gitops/components/ either contains
    `network-policies.yaml`, a verified shared owner coverage declaration, or appears in
    KNOWN_UNCOVERED with a reason;
  * a KNOWN_UNCOVERED entry that has become covered FAILS until removed (paid-off debt
    must leave the baseline, same shape as the route-conformance gate).

The cluster-side half (does the live agent agree) stays in runbook 0010 — a manifest can
only prove intent. The KPI printed here (`SUBJECTS=` + the coverage line) is the number
surfaced to the security excellence review.

Usage:  check-netpol-coverage.py [--root .] [--enforce]
        check-netpol-coverage.py --self-test
"""

from __future__ import annotations

import argparse
import json
import re
import yaml
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gatelib  # noqa: E402

GENERATED = "network-policies.yaml"

# Components with no generator-owned ingress policy today (measured 2026-09-04).
# Each entry owes a reason; removing the policy gap means removing the line.
KNOWN_UNCOVERED = {
    "argocd-sync-verifier": "CI-side verifier job, no inbound traffic",
    "external-dns": "controller, outbound-only (DNS provider API)",
    "external-secrets": "controller, outbound-only (secrets API)",
    "finops-scaledown": "CronJob actuator, no inbound traffic",
    "gradle-build-cache": "build infrastructure, not a runtime service",
    "image-expiry-watch": "read-only detector job, no inbound traffic",
    "infra-vuln-scanner": "scanner job, no inbound traffic",
    "ingress-nginx": "controller ConfigMaps only (the Helm app owns the workload), no pods of its own",
    "keycloak-realm-drift": "drift detector job, no inbound traffic",
    "mcp-synthetic-sandbox": "foundation has no live workloads; hand-authored namespace default deny and exact opt-in peer policies",
    "mcp-customer-route": "route-only (HTTPRoute + edge policies, ADR-0383), no workload; mcp-service's policy is generated into components/mcp",
    "developer-memory-edge": "route-only adoption of the live nginx hosts (ADR-0324); the Deployments stay outside this component, and zot-ingress is hand-adopted in edge-ingress-netpol.yaml",
    "keda-memory-edge-grant": "ReferenceGrant only (ADR-0324); the KEDA interceptor workload and its lack of a NetworkPolicy stay outside this component",
    "sandbox-posture-edge": "route-only adoption of posture-sandbox (ADR-0324); the Deployment stays outside this component, and posture-sso-ingress is hand-adopted in edge-ingress-netpol.yaml",
    "kyverno": "admission controller — policy covered by its own helm chart",
    "openbao": "secrets backend, hand-authored policies (runbook 0005/0006)",
    "platform": "umbrella dir, hosts no single workload",
    "registry-cache": "pull-through cache, infra not money-path",
    "sbom-drift-scanner": "scanner job, no inbound traffic",
    "temporal": "workflow engine, hand-authored policies (temporal-network-policies.yaml)",
    "vpa-objects": "recommender CRDs, no pods of its own",
    "alert-digest": "CronJob producer (ADR-0382), no inbound traffic; its hand-written policy denies all ingress",
    "volumeattachment-reaper": "CronJob actuator (API server only), no inbound traffic",
}


def components(root: Path) -> list[Path]:
    base = root / "openbank-infra/gitops/components"
    return sorted(p for p in base.iterdir() if p.is_dir())


def shared_owner_coverage(component: Path, owner: str) -> bool:
    """A split Deployment is covered only if an actual generated ingress policy selects it.

    No duplicate policy should be generated in the deployment-only component. Match every
    workload's namespace and real pod labels against the reviewed existing owner's policy.
    """
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]*", owner) or owner == component.name or (component / GENERATED).exists():
        return False
    try:
        policies = [doc for doc in yaml.safe_load_all((component.parent / owner / GENERATED).read_text())
                    if isinstance(doc, dict) and doc.get("kind") == "NetworkPolicy"
                    and doc.get("metadata", {}).get("labels", {}).get("open-bank.tech/derived") == "gen-network-policies"]
        workloads = [doc for path in sorted(component.iterdir()) if path.suffix in (".yaml", ".yml", ".json")
                     for doc in yaml.safe_load_all(path.read_text()) if doc is not None]
    except (OSError, yaml.YAMLError):
        return False
    if not workloads:
        return False
    for workload in workloads:
        if not isinstance(workload, dict) or workload.get("kind") != "Deployment":
            return False  # shared ownership is the deployment-only migration contract
        namespace = workload.get("metadata", {}).get("namespace")
        labels = workload.get("spec", {}).get("template", {}).get("metadata", {}).get("labels", {})
        if not namespace or not isinstance(labels, dict) or not labels:
            return False
        covered = False
        for policy in policies:
            spec = policy.get("spec", {})
            selector = spec.get("podSelector", {})
            match = selector.get("matchLabels", {})
            if (policy.get("metadata", {}).get("namespace") == namespace and "Ingress" in spec.get("policyTypes", [])
                    and isinstance(match, dict) and bool(match) and not selector.get("matchExpressions")
                    and all(labels.get(key) == value for key, value in match.items())):
                covered = True
                break
        if not covered:
            return False
    return True


def run(root: Path, enforce: bool) -> int:
    comps = components(root)
    owner_file = root / "openbank-infra/scripts/network-policy-owners.json"
    owners = json.loads(owner_file.read_text()) if owner_file.exists() else {}
    covered, uncovered, bad = [], [], 0
    for c in comps:
        if c.name in owners:
            if shared_owner_coverage(c, owners[c.name]):
                covered.append(c.name)
                print(f"  shared policy owner: {c.name} — {owners[c.name]}")
            else:
                uncovered.append(c.name)
                print(f"::error::{c.name}: shared policy owner {owners[c.name]} does not cover every declared workload")
                bad += 1
        else:
            (covered if (c / GENERATED).exists() else uncovered).append(c.name)
    missing = set(owners) - {component.name for component in comps}
    if missing:
        print(f"::error::shared policy ownership names missing components: {sorted(missing)}")
        bad += len(missing)
    gatelib.subjects(len(comps), "gitops components examined")
    pct = round(100 * len(covered) / len(comps)) if comps else 0
    print(f"netpol-coverage: {len(covered)}/{len(comps)} components carry the generated "
          f"ingress policy ({pct}%); {len(uncovered)} uncovered")

    for name in uncovered:
        if name in owners:
            continue
        if name in KNOWN_UNCOVERED:
            print(f"  baseline: {name} — {KNOWN_UNCOVERED[name]}")
        else:
            print(f"::error::component '{name}' has no {GENERATED} and no KNOWN_UNCOVERED "
                  f"entry — run gen-network-policies.py, or baseline it with a reason")
            bad += 1
    for name in KNOWN_UNCOVERED:
        if name in covered:
            print(f"::error::'{name}' is now covered — remove its KNOWN_UNCOVERED entry "
                  f"(paid-off debt must not linger in the baseline)")
            bad += 1
        # A baselined component that no longer exists at all is noted, not failed:
        # renames happen in other PRs and must not turn this gate red fleet-wide.
    if bad and enforce:
        print(f"netpol-coverage: {bad} violation(s)")
        return 1
    return 0


def self_test() -> int:
    import tempfile
    bad = 0
    with tempfile.TemporaryDirectory() as td:
        base = Path(td) / "openbank-infra/gitops/components"
        (base / "ledger").mkdir(parents=True)
        (base / "ledger" / GENERATED).write_text("# generated\n")
        (base / "kyverno").mkdir()          # baselined
        (base / "newsvc").mkdir()           # must be flagged
        if run(Path(td), enforce=True) == 0:
            print("self-test FAIL: uncovered unbaselined component not caught")
            bad += 1
        (base / "newsvc" / GENERATED).write_text("# generated\n")
        if run(Path(td), enforce=True) != 0:
            print("self-test FAIL: fully covered tree flagged")
            bad += 1
        # paid-off baseline entry must fail until removed
        (base / "kyverno" / GENERATED).write_text("# generated\n")
        if run(Path(td), enforce=True) == 0:
            print("self-test FAIL: stale baseline entry not caught")
            bad += 1
    with tempfile.TemporaryDirectory() as td:
        base = Path(td) / "openbank-infra/gitops/components"
        component = base / "runtime"
        owner = base / "shared-owner"
        component.mkdir(parents=True)
        owner.mkdir()
        mapping = Path(td) / "openbank-infra/scripts/network-policy-owners.json"
        mapping.parent.mkdir(parents=True)
        mapping.write_text(json.dumps({"runtime": "shared-owner"}))
        (component / "deployment.yaml").write_text("""kind: Deployment
metadata:
  namespace: shared
spec:
  template:
    metadata:
      labels: {app.kubernetes.io/name: runtime}
""")
        policy = """kind: NetworkPolicy
metadata:
  namespace: shared
  labels: {open-bank.tech/derived: gen-network-policies}
spec:
  policyTypes: [Ingress]
  podSelector:
    matchLabels: {app.kubernetes.io/name: runtime}
"""
        file = owner / GENERATED
        file.write_text(policy)
        if run(Path(td), enforce=True) == 1:
            print("self-test FAIL: actual shared policy covering every workload rejected")
            bad += 1
        file.write_text(policy.replace("name: runtime", "name: other"))
        if run(Path(td), enforce=True) == 0:
            print("self-test FAIL: shared owner with wrong selector accepted")
            bad += 1
        file.write_text(policy)
        (component / GENERATED).write_text(policy)
        if run(Path(td), enforce=True) == 0:
            print("self-test FAIL: duplicate generated owner accepted")
            bad += 1
    print("netpol-coverage self-test: " + ("clean" if not bad else f"{bad} failure(s)"))
    return 1 if bad else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    return run(Path(args.root), args.enforce)


if __name__ == "__main__":
    sys.exit(main())
