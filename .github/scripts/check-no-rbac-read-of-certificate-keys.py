#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""No gitops RBAC grant may read a Secret that holds a cert-manager private key.

Why this exists
---------------
A cert-manager `Certificate` writes its private key into `spec.secretName`. RBAC cannot narrow a
grant to one field of a Secret, so anything that may `get` that Secret can read `tls.key`, whatever
it meant to copy (often only the public `ca.crt`). The first draft of the edge gateway's dedicated
client-identity CA (#16847) did exactly that: a trust-projection Role with
`resourceNames: [edge-backend-client-tls]` handed the gateway's client key to the projection
identity, so whoever ran as it could impersonate the gateway the dedicated CA exists to protect.

What it checks
--------------
Scope is DERIVED: every `cert-manager.io` Certificate in the gitops tree gives (namespace, secretName).
A rule READS SECRETS when its apiGroups contain "" or "*", its resources contain "secrets" or "*",
and its verbs contain get / list / watch / "*". Such a rule is a finding for a namespace holding a
Certificate secret when its `resourceNames` include that secret, or when it has none (it then reads
every Secret there, keys included). The namespaces a rule reaches:

  * `Role` — its own namespace;
  * `ClusterRole` — every namespace a `RoleBinding` binds it in, and EVERY namespace when a
    `ClusterRoleBinding` binds it or when it carries an `rbac.authorization.k8s.io/aggregate-to-*`
    label (its rules then flow into a ClusterRole someone else binds);
  * a ClusterRole with an `aggregationRule` has rules only at runtime, so if it is bound where a
    Certificate secret lives it is reported as UNCHECKABLE rather than assumed clean.

A gitops YAML file that does not parse is itself a finding (an unparsed Role is an unchecked Role),
except a Helm/Go template (`{{` in the text), which no YAML parser can read and other gates own.

Exceptions: there are none today, and none should be needed (0 findings, no baseline file). The
optional `--baseline` exists only for a future, reviewed exception and is two-way (a stale line fails).

`--self-test` builds manifests in memory and asserts the findings in both directions.
"""

from __future__ import annotations

import argparse
import pathlib
import sys

import yaml

REPO = pathlib.Path(__file__).resolve().parents[2]
GITOPS = REPO / "openbank-infra" / "gitops"
READ_VERBS = {"get", "list", "watch", "*"}
AGGREGATE_LABEL = "rbac.authorization.k8s.io/aggregate-to-"
ALL = "*"  # "every namespace"


def load(root: pathlib.Path) -> tuple[list[tuple[str, dict]], list[str]]:
    docs, unparsed = [], []
    for path in sorted(root.rglob("*.yaml")):
        rel = str(path.relative_to(REPO)) if path.is_relative_to(REPO) else str(path)
        text = path.read_text(encoding="utf-8")
        try:
            for doc in yaml.safe_load_all(text):
                if isinstance(doc, dict):
                    docs.append((rel, doc))
        except yaml.YAMLError as e:
            if "{{" not in text:
                unparsed.append(f"{rel}: does not parse as YAML, so its RBAC is unchecked ({type(e).__name__})")
    return docs, unparsed


def reads_secrets(rule: dict) -> bool:
    groups = rule.get("apiGroups") or []
    resources = rule.get("resources") or []
    verbs = set(rule.get("verbs") or [])
    return ("" in groups or "*" in groups) and ("secrets" in resources or "*" in resources) and bool(READ_VERBS & verbs)


def findings(docs: list[tuple[str, dict]]) -> tuple[list[str], int]:
    keyed: dict[str, set[str]] = {}
    for _, doc in docs:
        if doc.get("kind") == "Certificate" and str(doc.get("apiVersion", "")).startswith("cert-manager.io"):
            ns = (doc.get("metadata") or {}).get("namespace")
            secret = (doc.get("spec") or {}).get("secretName")
            if ns and secret:
                keyed.setdefault(ns, set()).add(secret)

    # Where each ClusterRole is bound: a set of namespaces, or ALL.
    reach: dict[str, set[str]] = {}
    for _, doc in docs:
        ref = doc.get("roleRef") or {}
        if ref.get("kind") != "ClusterRole":
            continue
        if doc.get("kind") == "ClusterRoleBinding":
            reach.setdefault(ref.get("name"), set()).add(ALL)
        elif doc.get("kind") == "RoleBinding":
            ns = (doc.get("metadata") or {}).get("namespace")
            if ns:
                reach.setdefault(ref.get("name"), set()).add(ns)

    def namespaces(scope: set[str]) -> list[str]:
        return sorted(keyed) if ALL in scope else sorted(n for n in scope if n in keyed)

    out = []

    def judge(rel: str, what: str, rules: list, nss: list[str]) -> None:
        for rule in rules or []:
            if not reads_secrets(rule):
                continue
            names = rule.get("resourceNames")
            for ns in nss:
                if not names:
                    out.append(f"{rel}: {what} may read every Secret in {ns}, including cert-manager keys")
                for secret in sorted(set(names or []) & keyed[ns]):
                    out.append(f"{rel}: {what} may read Secret {ns}/{secret}, which holds a cert-manager private key")

    for rel, doc in docs:
        kind = doc.get("kind")
        meta = doc.get("metadata") or {}
        name = meta.get("name", "?")
        if kind == "Role":
            ns = meta.get("namespace")
            if ns in keyed:
                judge(rel, f"Role {ns}/{name}", doc.get("rules"), [ns])
        elif kind == "ClusterRole":
            scope = set(reach.get(name, set()))
            if any(k.startswith(AGGREGATE_LABEL) for k in (meta.get("labels") or {})):
                scope.add(ALL)
            nss = namespaces(scope)
            if doc.get("aggregationRule") is not None and nss:
                out.append(f"{rel}: ClusterRole {name} is aggregated (rules exist only at runtime) and bound "
                           f"where cert-manager keys live ({', '.join(nss)}): uncheckable, so not clean")
            judge(rel, f"ClusterRole {name}", doc.get("rules"), nss)
    return sorted(set(out)), sum(len(v) for v in keyed.values())


def self_test() -> int:
    cert = ("c", {"apiVersion": "cert-manager.io/v1", "kind": "Certificate",
                  "metadata": {"name": "x", "namespace": "ns"}, "spec": {"secretName": "leaf"}})

    def rule(**kw):
        base = {"apiGroups": [""], "resources": ["secrets"], "verbs": ["get"]}
        base.update(kw)
        return base

    def role(r, ns="ns"):
        return ("r", {"kind": "Role", "metadata": {"name": "r", "namespace": ns}, "rules": [r]})

    def crole(r=None, labels=None, aggregation=None):
        doc = {"kind": "ClusterRole", "metadata": {"name": "cr", "labels": labels or {}}, "rules": [r] if r else []}
        if aggregation is not None:
            doc["aggregationRule"] = aggregation
        return ("cr", doc)

    crb = ("b", {"kind": "ClusterRoleBinding", "metadata": {"name": "b"},
                 "roleRef": {"kind": "ClusterRole", "name": "cr"}})

    def rb(ns):
        return ("b", {"kind": "RoleBinding", "metadata": {"name": "b", "namespace": ns},
                      "roleRef": {"kind": "ClusterRole", "name": "cr"}})

    named = rule(resourceNames=["leaf"])
    cases = [
        ("Role, named key secret", [cert, role(named)], 1),
        ("Role, every secret (list)", [cert, role(rule(verbs=["list"]))], 1),
        ("Role, watch", [cert, role(rule(verbs=["watch"]))], 1),
        ("Role, verbs *", [cert, role(rule(verbs=["*"]))], 1),
        ("Role, resources *", [cert, role(rule(resources=["*"]))], 1),
        ("Role, apiGroups *", [cert, role(rule(apiGroups=["*"]))], 1),
        ("Role, public-only secret", [cert, role(rule(resourceNames=["pub"]))], 0),
        ("Role, write-only", [cert, role(rule(verbs=["create"]))], 0),
        ("Role, configmaps", [cert, role(rule(resources=["configmaps"]))], 0),
        ("Role, other apiGroup", [cert, role(rule(apiGroups=["example.io"]))], 0),
        ("Role, other namespace", [cert, role(rule(), ns="other")], 0),
        ("ClusterRole + ClusterRoleBinding", [cert, crole(named), crb], 1),
        ("RoleBinding -> ClusterRole in the cert namespace", [cert, crole(rule()), rb("ns")], 1),
        ("RoleBinding -> ClusterRole elsewhere", [cert, crole(rule()), rb("other")], 0),
        ("unbound ClusterRole", [cert, crole(rule())], 0),
        ("ClusterRole aggregated INTO others (aggregate-to label)",
         [cert, crole(rule(), labels={"rbac.authorization.k8s.io/aggregate-to-view": "true"})], 1),
        ("aggregated ClusterRole bound by a ClusterRoleBinding",
         [cert, crole(aggregation={"clusterRoleSelectors": [{"matchLabels": {"a": "b"}}]}), crb], 1),
        ("aggregated ClusterRole, unbound", [cert, crole(aggregation={"clusterRoleSelectors": []})], 0),
    ]
    bad = 0
    for label, docs, want in cases:
        got = len(findings(docs)[0])
        if got != want:
            print(f"self-test FAIL {label}: want {want}, got {got}")
            bad += 1
    # An unparseable, non-template file is reported; a Helm template is not.
    import tempfile
    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)
        (root / "broken.yaml").write_text("kind: Role\n  bad: [\n", encoding="utf-8")
        (root / "chart.yaml").write_text("kind: {{ .Values.kind }}\n  x: [\n", encoding="utf-8")
        unparsed = load(root)[1]
        if len(unparsed) != 1 or "broken.yaml" not in unparsed[0]:
            print(f"self-test FAIL unparseable files: {unparsed}")
            bad += 1
    total = len(cases) + 1
    print(f"rbac-certificate-keys self-test: {total - bad}/{total} cases, both directions.")
    return 1 if bad else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--baseline", type=pathlib.Path)
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    docs, unparsed = load(GITOPS)
    found, subjects = findings(docs)
    found = sorted(set(found) | set(unparsed))
    print(f"SUBJECTS={subjects}  # cert-manager Certificate secrets in gitops")
    base = set()
    if args.baseline and args.baseline.exists():
        base = {line.strip() for line in args.baseline.read_text().splitlines()
                if line.strip() and not line.startswith("#")}
    new, stale = [f for f in found if f not in base], sorted(base - set(found))
    for f in new:
        print(f"::error::rbac-certificate-keys: {f}")
    for s in stale:
        print(f"::error::rbac-certificate-keys: stale baseline line (debt paid, delete it): {s}")
    print(f"check-no-rbac-read-of-certificate-keys: {len(found)} finding(s), {len(new)} NEW, {len(stale)} stale.")
    return 1 if new or stale else 0


if __name__ == "__main__":
    sys.exit(main())
