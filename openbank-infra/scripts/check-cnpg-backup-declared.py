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
# THIRD RULE. The annotation satisfies THIS gate and nothing else: PostgresNoRecoveryPoint is
# silenced only by a record in this recording rule, so a cluster exempted by annotation alone
# passes CI and then pages critical until someone notices (mcp-synthetic-keycloak-db, 4 days,
# 2026-11-27). Both declarations are required; the file is part of the contract.
EXEMPT_RECORD = "openbank:cnpg_backup_exempt"
EXEMPT_RULES_FILE = "components/observability/prometheus-rules-db.yaml"


# FOURTH RULE: some exemptions hold only while the agent that writes the database is OFF.
# (namespace, cluster) -> (Deployment name, kill-switch env var). While the cluster carries the
# exemption annotation, that Deployment must exist in the same namespace and set the env var to
# the literal string "false". Turning the agent on therefore needs the backup first (dropping the
# annotation means declaring a barmanObjectStore, which the first rule then requires).
# vuln-intel-watcher (ADR-0408 S4): its DEFERRED / NOT_FILED / examination rows are audit evidence
# of the agent's non-actions that exists nowhere else, so it may not run on an unbacked database.
KILL_SWITCH_GATED_EXEMPTIONS = {
    ("vuln-intel-watcher", "vulnintel-db"): ("vuln-intel-watcher", "OPENBANK_VULN_INTEL_WATCHER_ENABLED"),
}


def kill_switch_values(gitops_dir: pathlib.Path):
    """(namespace, deployment, env name) -> value, for Deployments naming a gated kill switch.

    Only files that contain a switch's name are parsed: parsing the whole tree a second time
    doubled this gate's runtime. A file skipped here reads as "not found", which fires.
    """
    switches = {env for _, env in KILL_SWITCH_GATED_EXEMPTIONS.values()}
    found = {}
    for path in sorted(gitops_dir.rglob("*.yaml")):
        text = path.read_text()
        if not any(env in text for env in switches):
            continue
        try:
            docs = list(yaml.safe_load_all(text))
        except yaml.YAMLError:
            continue
        for doc in docs:
            if not isinstance(doc, dict) or doc.get("kind") != "Deployment":
                continue
            meta = doc.get("metadata") or {}
            pod = (((doc.get("spec") or {}).get("template") or {}).get("spec") or {})
            for c in pod.get("containers") or []:
                for e in c.get("env") or []:
                    if isinstance(e, dict) and "name" in e:
                        key = (meta.get("namespace"), meta.get("name"), e["name"])
                        found[key] = e.get("value") if "value" in e else "<valueFrom>"
    return found


def exempt_records(gitops_dir: pathlib.Path):
    """(namespace, cluster) pairs declared in the recording rule, or None if it cannot be read."""
    path = gitops_dir / EXEMPT_RULES_FILE
    try:
        docs = list(yaml.safe_load_all(path.read_text()))
    except (OSError, yaml.YAMLError):
        return None
    found = set()
    for doc in docs:
        if not isinstance(doc, dict):
            continue
        for group in (doc.get("spec") or {}).get("groups") or []:
            for rule in group.get("rules") or []:
                if rule.get("record") == EXEMPT_RECORD:
                    lab = rule.get("labels") or {}
                    found.add((lab.get("namespace"), lab.get("cluster")))
    return found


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


def check(
    gitops_dir: pathlib.Path, *, exemption_rules_root: pathlib.Path | None = None
) -> tuple[int, int]:
    findings = 0
    subjects = 0
    cluster_messages = []
    scheduled_messages = []
    annotated_exempt = []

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
                annotated_exempt.append((ns, name, path))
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
    if annotated_exempt:
        rules_root = exemption_rules_root if exemption_rules_root is not None else gitops_dir
        records = exempt_records(rules_root)
        for ns, name, path in annotated_exempt:
            if records is None:
                findings += 1
                cluster_messages.append(
                    f"::error file={path}::{ns}/{name} is exempt by annotation but "
                    f"{rules_root / EXEMPT_RULES_FILE} could not be read, so the {EXEMPT_RECORD} "
                    f"record that silences PostgresNoRecoveryPoint cannot be confirmed."
                )
            elif (ns, name) not in records:
                findings += 1
                cluster_messages.append(
                    f"::error file={path}::CNPG Cluster {ns}/{name} is exempt by annotation, but "
                    f"PostgresNoRecoveryPoint reads only {EXEMPT_RECORD}: the annotation passes "
                    f"this gate and the alert still pages critical. Add a record with "
                    f"namespace={ns}, cluster={name} in {EXEMPT_RULES_FILE}."
                )
    gated = [(ns, name, path) for ns, name, path in annotated_exempt
             if (ns, name) in KILL_SWITCH_GATED_EXEMPTIONS]
    if gated:
        values = kill_switch_values(gitops_dir)
        for ns, name, path in gated:
            deploy, env = KILL_SWITCH_GATED_EXEMPTIONS[(ns, name)]
            value = values.get((ns, deploy, env))
            if value != "false":
                findings += 1
                cluster_messages.append(
                    f"::error file={path}::CNPG Cluster {ns}/{name} is backup-exempt only while "
                    f"Deployment {ns}/{deploy} keeps {env}=\"false\", and it reads "
                    f"{value!r} (None = the Deployment or the env entry was not found). Land the "
                    f"backup (barmanObjectStore, tofu-first) before enabling the agent."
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
            (p / "m.yaml").write_text(yaml.safe_dump(doc))
            _, got = check(p)
        status = "ok" if got == want else "FAIL"
        if got != want:
            failures += 1
        print(f"  {status:4}  want={want} got={got}  {label}")

    # THIRD RULE: an annotation-exempt cluster also needs the alert's exemption record.
    exempt_doc = {
        "apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster",
        "metadata": {"name": "c", "namespace": "n",
                     "annotations": {EXEMPT_ANNOTATION: "scratch data, rebuilt on boot"}},
        "spec": {"instances": 1},
    }

    def rules(*pairs):
        return {"kind": "PrometheusRule", "spec": {"groups": [{"name": "x", "rules": [
            {"record": EXEMPT_RECORD, "expr": "vector(1)", "labels": {"namespace": n, "cluster": c}}
            for n, c in pairs]}]}}

    record_cases = [
        ("annotated AND recorded", rules(("n", "c")), 0),
        ("annotated, rules file has NO record — MUST fire (the alert would still page)", rules(), 1),
        ("annotated, record names a different cluster — MUST fire", rules(("n", "other")), 1),
        ("annotated, record names the same cluster in another namespace — MUST fire", rules(("m", "c")), 1),
        ("annotated, rules file missing — MUST fire (cannot confirm)", None, 1),
    ]
    for label, rules_doc, want in record_cases:
        with tempfile.TemporaryDirectory() as d:
            p = pathlib.Path(d)
            (p / "m.yaml").write_text(yaml.safe_dump(exempt_doc))
            if rules_doc is not None:
                (p / EXEMPT_RULES_FILE).parent.mkdir(parents=True)
                (p / EXEMPT_RULES_FILE).write_text(yaml.safe_dump(rules_doc))
            _, got = check(p)
        status = "ok" if got == want else "FAIL"
        if got != want:
            failures += 1
        print(f"  {status:4}  want={want} got={got}  {label}")
    # FOURTH RULE: a kill-switch-gated exemption holds only while the agent is off.
    gated_cluster = {
        "apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster",
        "metadata": {"name": "vulnintel-db", "namespace": "vuln-intel-watcher",
                     "annotations": {EXEMPT_ANNOTATION: "only while disabled"}},
        "spec": {"instances": 1},
    }

    def deployment(value):
        env = [] if value is None else [{"name": "OPENBANK_VULN_INTEL_WATCHER_ENABLED", "value": value}]
        return {"apiVersion": "apps/v1", "kind": "Deployment",
                "metadata": {"name": "vuln-intel-watcher", "namespace": "vuln-intel-watcher"},
                "spec": {"template": {"spec": {"containers": [{"name": "app", "env": env}]}}}}

    gated_cases = [
        ("gated exemption, agent off", deployment("false"), 0),
        ("gated exemption, agent ENABLED — MUST fire", deployment("true"), 1),
        ("gated exemption, kill-switch env absent — MUST fire (cannot confirm off)", deployment(None), 1),
        ("gated exemption, no Deployment at all — MUST fire", None, 1),
    ]
    for label, dep, want in gated_cases:
        with tempfile.TemporaryDirectory() as d:
            p = pathlib.Path(d)
            docs = [gated_cluster] + ([dep] if dep else [])
            (p / "m.yaml").write_text(yaml.safe_dump_all(docs))
            (p / EXEMPT_RULES_FILE).parent.mkdir(parents=True)
            (p / EXEMPT_RULES_FILE).write_text(yaml.safe_dump(rules(("vuln-intel-watcher", "vulnintel-db"))))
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
