#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A Stakater Reloader annotation is decoration unless a Reloader controller is declared in gitops.

Why: manifests carried `secret.reloader.stakater.com/match: "true"` on rotating credential
Secrets, but no Reloader runs anywhere, so a rotated secret restarted nothing and consumers kept
stale credentials until something else rolled the pod. The annotation reads like a control and
does nothing.

Rule: if any file under openbank-infra/ carries a `reloader.stakater.com` annotation, a Reloader
workload (an image or chart named `stakater/reloader` / `reloader`) must be declared there too.
Ratchet: the annotation sites present when this gate landed are listed in BASELINE and tolerated
until the controller decision is made; a NEW site fails, and a baseline entry that disappears is
reported so the list only shrinks.

Second rule (ADR-0099 Phase 2 guard): a workload that consumes a `*-db-dynamic` Secret — hourly
refresh, fresh credentials, 24h lease TTL — needs a rotation-restart mechanism shipped with it.
The only one this gate recognises is a declared Reloader controller; a workload referencing such a
Secret without one fails.

Cannot catch: a declared controller that is not actually synced/running in the cluster (that is a
runtime question), nor a `match` annotation whose consuming Deployment lacks `search: "true"`.
"""
import argparse
import pathlib
import re
import sys

import gatelib

ANNOTATION = re.compile(r"reloader\.stakater\.com/[A-Za-z.-]+")
CONTROLLER_KINDS = re.compile(r"^kind:\s*(Deployment|StatefulSet|DaemonSet|HelmRelease|Application)\s*$", re.M)
CONTROLLER_REF = re.compile(
    r"^\s*-?\s*(image:\s*[\"']?\S*/reloader(:|@|[\"']?\s*$)|chart:\s*[\"']?(stakater/)?reloader[\"']?\s*$)",
    re.M,
)


def _strip_comments(text: str) -> str:
    return "\n".join(line for line in text.splitlines() if not line.lstrip().startswith("#"))


def declares_controller(text: str) -> bool:
    """True only if ONE yaml document is a workload/HelmRelease/Application whose image or chart is reloader."""
    for doc in re.split(r"^---\s*$", _strip_comments(text), flags=re.M):
        if CONTROLLER_KINDS.search(doc) and CONTROLLER_REF.search(doc):
            return True
    return False

# Empty since #17808 deleted the eight decorative annotations (owner decision, #17807). The gate
# stays enforced as prevention; an entry needs a reason and is reported once it goes stale.
BASELINE: set[str] = set()

WORKLOAD_KINDS = re.compile(r"^kind:\s*(Deployment|StatefulSet|DaemonSet|Job|CronJob|Rollout)\s*$", re.M)
# A secretKeyRef / secretRef / volume secretName naming a rotating dynamic DB credential.
DYNAMIC_SECRET_REF = re.compile(r"^\s*-?\s*(name|secretName):\s*[\"']?[a-z0-9-]+-db-dynamic[\"']?\s*$", re.M)


def dynamic_secret_consumers(text: str) -> bool:
    for doc in re.split(r"^---\s*$", _strip_comments(text), flags=re.M):
        if WORKLOAD_KINDS.search(doc) and DYNAMIC_SECRET_REF.search(doc):
            return True
    return False


def scan(root: pathlib.Path):
    annotated, controller, n = set(), False, 0
    consumers = set()
    for p in sorted((root / "openbank-infra").rglob("*.y*ml")):
        n += 1
        text = p.read_text(errors="replace")
        rel = p.relative_to(root).as_posix()
        if declares_controller(text):
            controller = True
        if ANNOTATION.search(text):
            annotated.add(rel)
        if dynamic_secret_consumers(text):
            consumers.add(rel)
    scan.consumers = consumers
    return annotated, controller, n


def verdict(annotated, controller, baseline, consumers=frozenset()):
    if controller:
        return 0, []
    msgs = [
        f"{f}: workload consumes a rotating *-db-dynamic Secret but no rotation-restart mechanism "
        "(Reloader controller) is declared — ship one in the same change (#17807)"
        for f in sorted(consumers)
    ]
    msgs += [f"{f}: reloader annotation but no Reloader controller declared in gitops" for f in sorted(annotated - baseline)]
    stale = sorted(baseline - annotated)
    msgs += [f"{f}: baseline entry no longer annotated — remove it from BASELINE" for f in stale]
    return (1 if msgs else 0), msgs


def self_test():
    ok = True
    # negative case: a new annotated file with no controller must FAIL
    rc, _ = verdict({"x.yaml"}, False, set())
    ok &= rc == 1
    # baselined file tolerated
    rc, _ = verdict({"x.yaml"}, False, {"x.yaml"})
    ok &= rc == 0
    # stale baseline reported
    rc, _ = verdict(set(), False, {"x.yaml"})
    ok &= rc == 1
    # controller declared => annotations meaningful
    rc, _ = verdict({"x.yaml"}, True, set())
    ok &= rc == 0
    ok &= declares_controller("kind: Deployment\nspec:\n  containers:\n    - image: ghcr.io/stakater/reloader:v1.4.0\n")
    ok &= not declares_controller("kind: Deployment\nspec:\n  containers:\n    # image: ghcr.io/stakater/reloader:v1.4.0\n")
    ok &= not declares_controller("kind: Application\nspec:\n  source:\n    repoURL: https://stakater.github.io/x\n")
    ok &= not declares_controller("kind: ConfigMap\ndata:\n  image: ghcr.io/stakater/reloader:v1\n")
    ok &= declares_controller("kind: Application\nspec:\n  source:\n    chart: reloader\n")
    # empty baseline, nothing annotated => clean
    rc, _ = verdict(set(), False, set())
    ok &= rc == 0
    # Phase-2 rule
    dep = "kind: Deployment\nspec:\n  env:\n    - valueFrom:\n        secretKeyRef:\n          name: ledger-db-dynamic\n"
    ok &= dynamic_secret_consumers(dep)
    ok &= not dynamic_secret_consumers("kind: ExternalSecret\nspec:\n  target:\n    name: ledger-db-dynamic\n")
    ok &= not dynamic_secret_consumers(dep.replace("name: ledger", "# name: ledger"))
    rc, _ = verdict(set(), False, set(), {"d.yaml"})
    ok &= rc == 1
    rc, _ = verdict(set(), True, set(), {"d.yaml"})
    ok &= rc == 0
    # tmpdir end-to-end: scan() + verdict() on real trees
    import tempfile
    ann = 'metadata:\n  annotations:\n    secret.reloader.stakater.com/match: "true"\n'
    for extra, label in [(None, "no controller"), ("kind: Deployment\n# image: stakater/reloader:v1\n", "commented controller")]:
        with tempfile.TemporaryDirectory() as d:
            base = pathlib.Path(d) / "openbank-infra"
            base.mkdir()
            (base / "s.yaml").write_text(ann)
            if extra:
                (base / "r.yaml").write_text(extra)
            a, c, _ = scan(pathlib.Path(d))
            rc, _ = verdict(a, c, set())
            if rc != 1:
                print(f"self-test: {label} tree should fail")
                ok = False
    ok &= bool(ANNOTATION.search('  secret.reloader.stakater.com/match: "true"'))
    ok &= not ANNOTATION.search("  argocd.argoproj.io/compare-options: IgnoreExtraneous")
    print("self-test", "PASS" if ok else "FAIL")
    return 0 if ok else 1


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    root = pathlib.Path(a.root)
    annotated, controller, n = scan(root)
    gatelib.subjects(n, "openbank-infra yaml files scanned")
    rc, msgs = verdict(annotated, controller, BASELINE, scan.consumers)
    for m in msgs:
        print(f"::error::{m}")
    print(f"reloader annotations: {len(annotated)} file(s); controller declared: {controller}")
    return rc


if __name__ == "__main__":
    sys.exit(main())
