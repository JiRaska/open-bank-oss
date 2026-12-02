#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""No gitops Role may read a Secret that holds a cert-manager private key.

Why this exists
---------------
A cert-manager `Certificate` writes its private key into `spec.secretName`. RBAC cannot narrow a
grant to one field of a Secret, so a Role that may `get` that Secret can read `tls.key`, whatever the
consumer meant to copy (often only the public `ca.crt`). The first draft of the edge gateway's
dedicated client-identity CA (#16847) did exactly that: a trust-projection Role with
`resourceNames: [edge-backend-client-tls]` handed the gateway's client key to the projection
identity, so whoever ran as it could impersonate the gateway the dedicated CA exists to protect.

What it checks
--------------
Scope is DERIVED: every `cert-manager.io` Certificate in the gitops tree gives (namespace, secretName).
For every `Role` in the same namespace, a rule on `secrets` with a read verb (get / list / watch / *)
is a finding when its `resourceNames` include a Certificate secret, or when it has no
`resourceNames` at all (it then reads every Secret in the namespace, keys included).
Today's exceptions sit in a two-way baseline (a new finding fails; a stale line fails too).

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


def load(root: pathlib.Path) -> list[tuple[str, dict]]:
    docs = []
    for path in sorted(root.rglob("*.yaml")):
        try:
            for doc in yaml.safe_load_all(path.read_text()):
                if isinstance(doc, dict):
                    docs.append((str(path.relative_to(REPO) if path.is_relative_to(REPO) else path), doc))
        except yaml.YAMLError:
            continue  # templated/Helm files; other gates own YAML validity
    return docs


def findings(docs: list[tuple[str, dict]]) -> tuple[list[str], int]:
    keyed: dict[str, set[str]] = {}
    for _, doc in docs:
        if doc.get("kind") == "Certificate" and str(doc.get("apiVersion", "")).startswith("cert-manager.io"):
            ns = (doc.get("metadata") or {}).get("namespace")
            secret = (doc.get("spec") or {}).get("secretName")
            if ns and secret:
                keyed.setdefault(ns, set()).add(secret)
    out = []
    for rel, doc in docs:
        if doc.get("kind") != "Role":
            continue
        meta = doc.get("metadata") or {}
        ns, name = meta.get("namespace"), meta.get("name", "?")
        if ns not in keyed:
            continue
        for rule in doc.get("rules") or []:
            if "secrets" not in (rule.get("resources") or []) and "*" not in (rule.get("resources") or []):
                continue
            if not READ_VERBS & set(rule.get("verbs") or []):
                continue
            names = rule.get("resourceNames")
            if not names:
                out.append(f"{rel}: Role {ns}/{name} may read every Secret, including cert-manager keys")
                continue
            for secret in sorted(set(names) & keyed[ns]):
                out.append(f"{rel}: Role {ns}/{name} may read Secret {secret}, which holds a cert-manager private key")
    return sorted(set(out)), sum(len(v) for v in keyed.values())


def self_test() -> int:
    cert = ("c", {"apiVersion": "cert-manager.io/v1", "kind": "Certificate",
                  "metadata": {"name": "x", "namespace": "ns"}, "spec": {"secretName": "leaf"}})

    def role(rule):
        return ("r", {"kind": "Role", "metadata": {"name": "r", "namespace": "ns"}, "rules": [rule]})

    cases = [
        ("named key secret", [cert, role({"resources": ["secrets"], "verbs": ["get"], "resourceNames": ["leaf"]})], 1),
        ("all secrets", [cert, role({"resources": ["secrets"], "verbs": ["list"]})], 1),
        ("public-only secret", [cert, role({"resources": ["secrets"], "verbs": ["get"], "resourceNames": ["pub"]})], 0),
        ("write-only", [cert, role({"resources": ["secrets"], "verbs": ["create"], "resourceNames": ["leaf"]})], 0),
        ("configmaps", [cert, role({"resources": ["configmaps"], "verbs": ["get"]})], 0),
        ("other namespace", [cert, ("r", {"kind": "Role", "metadata": {"name": "r", "namespace": "other"},
                                         "rules": [{"resources": ["secrets"], "verbs": ["get"]}]})], 0),
    ]
    bad = 0
    for label, docs, want in cases:
        got = len(findings(docs)[0])
        if got != want:
            print(f"self-test FAIL {label}: want {want}, got {got}")
            bad += 1
    print(f"rbac-certificate-keys self-test: {len(cases) - bad}/{len(cases)} cases, both directions.")
    return 1 if bad else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--baseline", type=pathlib.Path)
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    found, subjects = findings(load(GITOPS))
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
