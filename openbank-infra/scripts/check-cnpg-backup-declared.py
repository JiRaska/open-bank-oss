#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Every CNPG Cluster in gitops declares a backup, or says in place why it does not.

WHY THIS EXISTS, AND WHY check-db-backup-associations.py CANNOT DO IT.

That gate asserts a declared backup is correctly wired: a cluster declaring
`barmanObjectStore` must have a matching `aws_eks_pod_identity_association` in
db-backups.tf, or its WAL archiving fails silently. It is enforced, and it works.

Its subject set, though, is exactly "clusters that declare a barmanObjectStore" -- the
scan does `if not dest: continue`. A cluster with no backup block at all is not a
mismatched pair, so it is skipped, and skipped is indistinguishable from clean. The
gate that exists to make an unrecoverable database visible therefore cannot see the
most unrecoverable kind: the one that never asked to be backed up.

Measured against the sandbox on 2026-08-16: 59 live CNPG clusters, 57 with a recovery
point, 0 declared-but-unrecoverable -- and 2 with no backup declared at all. The
sibling gate reported clean on all of it, correctly and uselessly.

WHAT THIS ASSERTS

For every CNPG Cluster manifest under gitops, one of:
  * `spec.backup.barmanObjectStore.destinationPath` is set -- the other gate takes over
    from there and checks it is actually wired; or
  * the metadata carries `open-bank.tech/backup-exempt-reason: "<why>"`, non-empty.

The exemption is an ANNOTATION ON THE CLUSTER, deliberately, not an entry in a list
kept beside the manifests. A separate list is free to drift from the thing it
describes and nothing notices -- which is the defect this repo keeps re-finding. An
annotation moves with the file, is visible to anyone reading the manifest, and cannot
outlive the cluster it excuses.

WHAT IT CANNOT SEE, STATED SO NOBODY READS ITS SILENCE AS COVERAGE

A database that is not in gitops at all. `glitchtip-pg` in the observability namespace
is live and has no backup, and it is deployed by a third-party chart rather than by a
manifest in this tree, so no gitops-scoped check can reach it. This gate's subject is
the gitops tree, and that is a smaller set than "the databases that exist". Comparing
the two needs cluster access and belongs in a runtime control, not here.
"""
from __future__ import annotations

import argparse
import pathlib
import sys

import yaml

CNPG_API_PREFIX = "postgresql.cnpg.io/"
EXEMPT_ANNOTATION = "open-bank.tech/backup-exempt-reason"


def cnpg_resources(gitops_dir: pathlib.Path):
    """Parse each manifest once and yield CNPG Clusters and ScheduledBackups."""
    for path in sorted(gitops_dir.rglob("*.yaml")):
        try:
            docs = list(yaml.safe_load_all(path.read_text()))
        except yaml.YAMLError:
            continue
        for doc in docs:
            if not isinstance(doc, dict):
                continue
            if not str(doc.get("apiVersion", "")).startswith(CNPG_API_PREFIX):
                continue
            if doc.get("kind") in ("Cluster", "ScheduledBackup"):
                yield doc, path


EXEMPT_RECORD = "openbank:cnpg_backup_exempt"


def alert_exempt_clusters(gitops_dir: pathlib.Path) -> set[tuple[str, str]]:
    """(namespace, cluster) pairs the PostgresNoRecoveryPoint alert is told to excuse.

    The alert subtracts `openbank:cnpg_backup_exempt`, a recording rule that lives in a
    PrometheusRule far from the Cluster manifests. The annotation excuses a cluster from THIS
    gate; only an entry in that rule excuses it from the alert. They are two lists kept by hand
    in two places, and 2026-12-01 showed what that costs: `mcp-synthetic-keycloak-db` carried
    the annotation, this gate passed it, and PostgresNoRecoveryPoint paged critical on it for
    as long as the cluster existed.
    """
    found: set[tuple[str, str]] = set()
    for path in sorted(gitops_dir.rglob("*.yaml")):
        try:
            docs = list(yaml.safe_load_all(path.read_text()))
        except yaml.YAMLError:
            continue
        for doc in docs:
            if not isinstance(doc, dict) or doc.get("kind") != "PrometheusRule":
                continue
            for group in ((doc.get("spec") or {}).get("groups") or []):
                for rule in group.get("rules") or []:
                    if rule.get("record") == EXEMPT_RECORD:
                        labels = rule.get("labels") or {}
                        found.add((str(labels.get("namespace", "")), str(labels.get("cluster", ""))))
    return found


def check(gitops_dir: pathlib.Path) -> tuple[int, int]:
    findings = 0
    subjects = 0
    alert_exempt = alert_exempt_clusters(gitops_dir)
    cluster_messages = []
    scheduled_messages = []

    # SECOND RULE: a declared backup is not a recovery point until a BASE backup exists.
    #
    # WAL archiving starts with the cluster; the first base backup waits for the schedule, and
    # until it lands `status.firstRecoverabilityPoint` is empty and no restore is possible while
    # `Ready` and `ContinuousArchiving` both read True. Measured 2026-09-13: `wealth/wealth-db`
    # was created at 22:58Z with a daily schedule of 04:55 and spent FIVE HOURS unrestorable,
    # with WALs in the bucket and zero base backups. Nothing alerts on that window.
    #
    # `spec.immediate` closes it — the operator takes the first backup at creation
    # ("Scheduled immediate backup now", measured on a fresh object). The reason it must be in
    # the MANIFEST, and cannot be added to a running estate as a remediation, is that CNPG reads
    # it only on the first reconcile: an object whose `status.lastCheckTime` is already set never
    # evaluates it again, so patching one is inert (measured on two live ScheduledBackups, zero
    # new backups). It is a property of the object's birth, which makes it a gate's business.
    for doc, path in cnpg_resources(gitops_dir):
        meta = doc.get("metadata") or {}
        spec = doc.get("spec") or {}
        ns = meta.get("namespace", "<no-namespace>")
        if doc["kind"] == "Cluster":
            subjects += 1
            name = meta.get("name", "<unnamed>")
            dest = ((spec.get("backup") or {}).get("barmanObjectStore") or {}).get("destinationPath", "")
            if dest:
                continue
            reason = ((meta.get("annotations") or {}).get(EXEMPT_ANNOTATION) or "").strip()
            if reason:
                cluster_messages.append(f"  exempt: {ns}/{name} — {reason}")
                if (ns, name) not in alert_exempt:
                    findings += 1
                    cluster_messages.append(
                        f"::error file={path}::CNPG Cluster {ns}/{name} is annotated "
                        f"{EXEMPT_ANNOTATION} but has no `record: {EXEMPT_RECORD}` entry "
                        f"(labels namespace={ns}, cluster={name}) in any PrometheusRule, so "
                        f"PostgresNoRecoveryPoint pages critical on it forever. Add the entry "
                        f"next to the existing ones in prometheus-rules-db.yaml."
                    )
                continue
            findings += 1
            cluster_messages.append(
                f"::error file={path}::CNPG Cluster {ns}/{name} declares no "
                f"spec.backup.barmanObjectStore, so it has no recovery point and nothing else "
                f"reports it — check-db-backup-associations only inspects clusters that DO declare "
                f"one. Either add a barmanObjectStore, or annotate the cluster with "
                f'{EXEMPT_ANNOTATION}: "<why this database is disposable>".'
            )
        else:
            if spec.get("immediate"):
                continue
            findings += 1
            cluster = (spec.get("cluster") or {}).get("name") or "<no-cluster>"
            scheduled_messages.append(
                f"::error file={path}::ScheduledBackup for {ns}/{cluster} does not set "
                f"spec.immediate: true, so the cluster has no recovery point between its creation "
                f"and the first scheduled run — up to a full schedule interval, during which Ready "
                f"and ContinuousArchiving both read True. Set immediate: true; CNPG honours it only "
                f"at creation, so it cannot be added later to a cluster that already exists."
            )
    for message in cluster_messages + scheduled_messages:
        print(message)
    return subjects, findings


def self_test() -> int:
    """Falsify in both directions: the gate must FIRE on a bare cluster and must NOT on the others.

    A self-test that only builds a passing case proves the gate can be silent, which is
    the one thing never in doubt.
    """
    import tempfile

    def _exempt_rule(namespace: str, cluster: str) -> dict:
        return {
            "apiVersion": "monitoring.coreos.com/v1", "kind": "PrometheusRule",
            "metadata": {"name": "r", "namespace": "observability"},
            "spec": {"groups": [{"name": "g", "rules": [
                {"record": EXEMPT_RECORD, "expr": "vector(1)",
                 "labels": {"namespace": namespace, "cluster": cluster}}]}]},
        }

    cases = [
        ("declares a backup", {
            "apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster",
            "metadata": {"name": "a", "namespace": "n"},
            "spec": {"backup": {"barmanObjectStore": {"destinationPath": "s3://x"}}},
        }, 0),
        ("no backup, no reason — MUST fire", {
            "apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster",
            "metadata": {"name": "b", "namespace": "n"},
            "spec": {"instances": 1},
        }, 1),
        ("no backup, exempt with a reason, alert told — ok", [{
            "apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster",
            "metadata": {"name": "c", "namespace": "n",
                         "annotations": {EXEMPT_ANNOTATION: "scratch data, rebuilt on boot"}},
            "spec": {"instances": 1},
        }, _exempt_rule("n", "c")], 0),
        ("exempt by annotation but alert NOT told — MUST fire", {
            "apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster",
            "metadata": {"name": "c", "namespace": "n",
                         "annotations": {EXEMPT_ANNOTATION: "scratch data, rebuilt on boot"}},
            "spec": {"instances": 1},
        }, 1),
        ("alert exempts a different cluster with the same name elsewhere — MUST fire", [{
            "apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster",
            "metadata": {"name": "c", "namespace": "n",
                         "annotations": {EXEMPT_ANNOTATION: "scratch data, rebuilt on boot"}},
            "spec": {"instances": 1},
        }, _exempt_rule("other", "c")], 1),
        ("empty reason is not a reason — MUST fire", {
            "apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster",
            "metadata": {"name": "d", "namespace": "n",
                         "annotations": {EXEMPT_ANNOTATION: "   "}},
            "spec": {"instances": 1},
        }, 1),
        ("a ScheduledBackup with immediate: true", {
            "apiVersion": "postgresql.cnpg.io/v1", "kind": "ScheduledBackup",
            "metadata": {"name": "f-daily", "namespace": "n"},
            "spec": {"schedule": "0 0 3 * * *", "immediate": True, "cluster": {"name": "f"}},
        }, 0),
        ("a ScheduledBackup WITHOUT immediate — MUST fire", {
            "apiVersion": "postgresql.cnpg.io/v1", "kind": "ScheduledBackup",
            "metadata": {"name": "g-daily", "namespace": "n"},
            "spec": {"schedule": "0 0 3 * * *", "cluster": {"name": "g"}},
        }, 1),
        ("immediate: false is not immediate — MUST fire", {
            "apiVersion": "postgresql.cnpg.io/v1", "kind": "ScheduledBackup",
            "metadata": {"name": "h-daily", "namespace": "n"},
            "spec": {"schedule": "0 0 3 * * *", "immediate": False, "cluster": {"name": "h"}},
        }, 1),
        ("a non-CNPG ScheduledBackup is not a subject", {
            "apiVersion": "example.com/v1", "kind": "ScheduledBackup",
            "metadata": {"name": "i-daily", "namespace": "n"},
            "spec": {"cluster": {"name": "i"}},
        }, 0),
        ("a non-CNPG kind: Cluster is not a subject", {
            "apiVersion": "cluster.x-k8s.io/v1", "kind": "Cluster",
            "metadata": {"name": "e", "namespace": "n"}, "spec": {},
        }, 0),
    ]
    failures = 0
    for label, doc, want in cases:
        with tempfile.TemporaryDirectory() as d:
            p = pathlib.Path(d)
            (p / "m.yaml").write_text(yaml.safe_dump_all(doc if isinstance(doc, list) else [doc]))
            _, got = check(p)
        status = "ok" if got == want else "FAIL"
        if got != want:
            failures += 1
        print(f"  {status:4}  want={want} got={got}  {label}")
    print("self-test: PASS" if not failures else f"self-test: FAIL ({failures})")
    return 1 if failures else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--gitops", default="openbank-infra/gitops")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--enforce", action="store_true")
    args = ap.parse_args()

    if args.self_test:
        return self_test()

    gitops = pathlib.Path(args.gitops)
    if not gitops.is_dir():
        print(f"::error::{gitops} is not a directory — refusing to report clean on an unread tree.")
        return 1

    subjects, findings = check(gitops)
    print(f"SUBJECTS={subjects}  # CNPG Cluster manifests under {gitops}")
    if subjects == 0:
        print("::error::found no CNPG Cluster manifests at all — that is a broken scan, not a clean tree.")
        return 1
    if findings:
        print(f"{findings} CNPG cluster(s) with no declared backup and no stated reason.")
        return 1 if args.enforce else 0
    print("OK: every CNPG cluster in gitops declares a backup or says why it does not.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
