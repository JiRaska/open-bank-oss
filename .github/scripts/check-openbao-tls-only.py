#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""OpenBao is reached over TLS only (#18710).

Two findings, both mechanical:

  client    an in-cluster OpenBao address written with `http://` — a Service DNS name in the
            `vault` namespace (openbao.vault.svc, openbao-active.vault.svc, vault.vault.svc).
            Scanned in gitops manifests, every `src/main` tree and admin-ui `src/`, so a code
            default, a ClusterSecretStore `server:`, a CronJob env value and a shell default
            are all covered. The ASVS V9.1 gate sees only Deployment env values.
  listener  an OpenBao server config that disables TLS on a listener (`tls_disable = 1|true`)
            or the chart switch that does the same (`global.tlsDisable: true`).

KNOWN_PLAINTEXT_LISTENERS is the declared debt, and it is checked in BOTH directions: a file
listed there that no longer disables TLS fails too, so the entry cannot outlive the listener.

Out of scope on purpose: localhost/127.0.0.1 addresses (docker-compose dev server, tests,
port-forward recipes) — those never cross a network.
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

CLIENT_RE = re.compile(r"http://(?:openbao(?:-active|-standby|-internal)?|vault)\.vault\.svc\b")
# A `vault`-namespace Service on the API port with no scheme, or with any scheme but https
# (`openbao.vault.svc:8200` in an egress allow-list, a bare host:port env, a tofu address).
BARE_RE = re.compile(r"[\w./:-]*\.vault\.svc(?:\.cluster\.local)?:8200\b")
# A NetworkPolicy rule admitting the plaintext API port to the OpenBao/Vault pods.
# Either a pod label (app.kubernetes.io/name: vault|openbao) or a namespaceSelector on the `vault`
# namespace alone: a namespace-wide rule admits the OpenBao pods just as surely, so it counts too.
NETPOL_SELECTOR_RE = re.compile(
    r"(?:app\.kubernetes\.io/name|kubernetes\.io/metadata\.name):\s*[\"']?(?:vault|openbao)[\"']?\s*$"
)
# Both shapes: `port: 8200` under a `- protocol:` item, and the list-item form `- port: 8200`.
NETPOL_PORT_RE = re.compile(r"^\s*(?:-\s*)?port:\s*[\"']?8200[\"']?\s*$")
NETPOL_WINDOW = 8
# In-pod tooling (`kubectl exec openbao-0 -- ... BAO_ADDR=http://127.0.0.1:8200`): the listener
# behind 127.0.0.1:8200 inside the OpenBao pod is TLS since #18710 phase 2, so http there is a dead
# command (and a plaintext one if the listener ever regressed). Keyed on the pod name so the
# docker-compose dev server on localhost stays out of scope.
INPOD_RE = re.compile(r"\b(?:openbao|vault)-0\b.*http://(?:127\.0\.0\.1|localhost):8200\b")
LISTENER_RES = (
    re.compile(r"^\s*tls_disable\s*=\s*(?:1|true|\"(?:1|true)\")\s*(?:#.*)?$", re.IGNORECASE),
    re.compile(r"^\s*tlsDisable:\s*(?:true|\"true\")\s*(?:#.*)?$"),
)
SCOPE_PREFIXES = ("openbank-infra/", ".github/", "scripts/")
SCOPE_SUBSTRINGS = ("/src/main/",)
ADMIN_UI_SRC = "openbank-admin-ui/src/"
SKIP_SUFFIXES = (".md", ".png", ".jpg", ".svg", ".lock", ".json", ".lock.hcl")
# This gate quotes the patterns it rejects in its own self-test.
SKIP_PATHS = {".github/scripts/check-openbao-tls-only.py"}

# Declared debt, path -> reason. Both sets are checked in BOTH directions (a stale entry fails).
# Empty since #18710 phase 2 made 8200 a TLS listener. Keep it empty: a new entry is new debt.
KNOWN_PLAINTEXT_LISTENERS: dict[str, str] = {}
# NetworkPolicies admitting 8200 to the OpenBao/Vault pods.
KNOWN_PLAINTEXT_NETPOLS: dict[str, str] = {
    "openbank-infra/k8s/base/network-policies.yaml": (
        "legacy pre-GitOps kustomize tree: not deployed by any ArgoCD Application; read only by the "
        "public-readiness audit (.github/scripts/public-readiness-audit.sh)"
    ),
}


def in_scope(path: str) -> bool:
    if path.endswith(SKIP_SUFFIXES) or path in SKIP_PATHS:
        return False
    return (
        path.startswith(SCOPE_PREFIXES)
        or path.startswith(ADMIN_UI_SRC)
        or any(s in path for s in SCOPE_SUBSTRINGS)
    )


def scan(files: dict[str, str]) -> tuple[list[str], set[str], set[str]]:
    """Returns (client findings, files whose listener disables TLS, files whose netpol admits 8200)."""
    client: list[str] = []
    listeners: set[str] = set()
    netpols: set[str] = set()
    for path, text in sorted(files.items()):
        if not in_scope(path):
            continue
        lines = text.splitlines()
        for n, line in enumerate(lines, 1):
            plaintext = bool(CLIENT_RE.search(line)) or any(
                not m.group().startswith("https://") for m in BARE_RE.finditer(line)
            )
            plaintext = plaintext or bool(INPOD_RE.search(line))
            if plaintext:
                client.append(f"{path}:{n}: plaintext OpenBao address: {line.strip()}")
            if any(r.match(line) for r in LISTENER_RES):
                listeners.add(path)
            if NETPOL_SELECTOR_RE.search(line) and any(
                NETPOL_PORT_RE.match(nxt) for nxt in lines[n : n + NETPOL_WINDOW]
            ):
                netpols.add(path)
    return client, listeners, netpols


def evaluate(
    files: dict[str, str],
    known: set[str] | dict[str, str],
    known_netpols: set[str] | dict[str, str] = frozenset(),
) -> list[str]:
    client, listeners, netpols = scan(files)
    known, known_netpols = set(known), set(known_netpols)
    errors = list(client)
    errors += [f"{p}: OpenBao listener with TLS disabled (not declared in KNOWN_PLAINTEXT_LISTENERS)"
               for p in sorted(listeners - known)]
    errors += [f"{p}: STALE KNOWN_PLAINTEXT_LISTENERS entry — the listener no longer disables TLS; delete it"
               for p in sorted(known - listeners)]
    errors += [f"{p}: NetworkPolicy admits plaintext 8200 to OpenBao (not declared in KNOWN_PLAINTEXT_NETPOLS)"
               for p in sorted(netpols - known_netpols)]
    errors += [f"{p}: STALE KNOWN_PLAINTEXT_NETPOLS entry — no 8200 rule to OpenBao any more; delete it"
               for p in sorted(known_netpols - netpols)]
    return errors


def tracked_files(root: Path) -> dict[str, str]:
    out = subprocess.run(["git", "-C", str(root), "ls-files", "-z"], check=True, capture_output=True).stdout
    files: dict[str, str] = {}
    for raw in out.split(b"\0"):
        path = raw.decode()
        if not path or not in_scope(path):
            continue
        try:
            files[path] = (root / path).read_text(encoding="utf-8")
        except (UnicodeDecodeError, FileNotFoundError, IsADirectoryError):
            continue
    return files


def self_test() -> int:
    bao = "openbank-infra/gitops/apps/openbao.yaml"
    cases = [
        # (name, files, known, expected error count)
        ("clean https client", {"openbank-infra/gitops/c/a.yaml": "value: https://openbao.vault.svc:8203\n"}, set(), 0),
        ("plaintext client in gitops", {"openbank-infra/gitops/c/a.yaml": "server: http://openbao.vault.svc:8200\n"}, set(), 1),
        ("plaintext active svc", {"openbank-infra/gitops/c/a.yaml": "x: http://openbao-active.vault.svc:8200\n"}, set(), 1),
        ("plaintext code default", {"svc/src/main/kotlin/A.kt": 'defaultValue = "http://openbao.vault.svc:8200"\n'}, set(), 1),
        ("plaintext admin-ui", {"openbank-admin-ui/src/lib/x.ts": "'http://openbao.vault.svc:8200/v1'\n"}, set(), 1),
        ("test tree out of scope", {"svc/src/test/kotlin/A.kt": 'baoAddr = "http://openbao.vault.svc:8200"\n'}, set(), 0),
        ("in-pod exec http to 8200", {"openbank-infra/scripts/x.sh": 'kubectl -n vault exec -i openbao-0 -- env VAULT_ADDR=http://127.0.0.1:8200 bao status\n'}, set(), 1),
        ("in-pod exec https to 8200", {"openbank-infra/scripts/x.sh": 'kubectl -n vault exec -i openbao-0 -- env VAULT_ADDR=https://127.0.0.1:8200 bao status\n'}, set(), 0),
        ("localhost out of scope", {"openbank-infra/gitops/c/a.yaml": "BAO_ADDR=http://127.0.0.1:8200\n"}, set(), 0),
        ("tls_disable undeclared", {bao: "  tls_disable     = 1\n"}, set(), 1),
        ("tls_disable true undeclared", {bao: 'tls_disable = "true"\n'}, set(), 1),
        ("chart tlsDisable undeclared", {bao: "          tlsDisable: true\n"}, set(), 1),
        ("tls_disable declared", {bao: "  tls_disable = 1\n"}, {bao}, 0),
        ("declared but paid off", {bao: '  tls_min_version = "tls13"\n'}, {bao}, 1),
        ("tls_disable = 0 is fine", {bao: "  tls_disable = 0\n  tlsDisable: false\n"}, set(), 0),
        ("comment mentioning it", {bao: "# never set tls_disable = 1 here\n"}, set(), 0),
        ("bare host:port, no scheme", {"openbank-infra/gitops/c/a.yaml": "egress: openbao.vault.svc:8200;http\n"}, set(), 1),
        ("bare fqdn host:port", {"openbank-infra/k8s/x.yaml": "addr: openbao.vault.svc.cluster.local:8200\n"}, set(), 1),
        ("https on 8200 is TLS", {"openbank-infra/gitops/c/a.yaml": "x: https://openbao.vault.svc:8200\n"}, set(), 0),
        ("tofu file in scope", {"openbank-infra/aws/envs/x/variables.tf": 'default = "http://openbao.vault.svc:8200"\n'}, set(), 1),
        ("workflow in scope", {".github/workflows/x.yml": "BAO_ADDR: http://openbao.vault.svc:8200\n"}, set(), 1),
        ("top-level script in scope", {"scripts/x.sh": "BAO_ADDR=openbao.vault.svc:8200\n"}, set(), 1),
        ("port-forward localhost out of scope", {"openbank-infra/scripts/x.sh": "BAO_ADDR=http://127.0.0.1:8200\n"}, set(), 0),
        ("8203 bare is fine", {"openbank-infra/gitops/c/a.yaml": "openbao.vault.svc:8203\n"}, set(), 0),
    ]
    netpol = "openbank-infra/k8s/base/network-policies.yaml"
    np_text = "    - to:\n        - podSelector:\n            matchLabels:\n              app.kubernetes.io/name: vault\n      ports:\n        - protocol: TCP\n          port: 8200\n"
    gitops_np = "openbank-infra/gitops/components/x/network-policies.yaml"
    np_item = ("  egress:\n    - to:\n        - podSelector:\n            matchLabels:\n"
               "              app.kubernetes.io/name: openbao\n      ports:\n        - port: 8200\n")
    np_ns = ("  egress:\n    - to:\n        - namespaceSelector:\n            matchLabels:\n"
             "              kubernetes.io/metadata.name: vault\n      ports:\n        - port: 8200\n          protocol: TCP\n")
    netpol_cases = [
        ("netpol 8200 undeclared", {netpol: np_text}, set(), 1),
        ("netpol 8200 declared", {netpol: np_text}, {netpol}, 0),
        ("netpol declared but paid off", {netpol: np_text.replace("8200", "8203")}, {netpol}, 1),
        ("netpol 8200 to another app", {netpol: np_text.replace("name: vault", "name: redis")}, set(), 0),
        ("gitops netpol list-item port, openbao pod", {gitops_np: np_item}, set(), 1),
        ("gitops netpol list-item port, vault namespace only", {gitops_np: np_ns}, set(), 1),
        ("gitops netpol list-item port 8203", {gitops_np: np_item.replace("8200", "8203")}, set(), 0),
    ]
    failed = 0
    runs = [(n, f, k, set(), w) for n, f, k, w in cases] + [(n, f, set(), k, w) for n, f, k, w in netpol_cases]
    for name, files, known, known_np, want in runs:
        got = len(evaluate(files, known, known_np))
        ok = got == want
        failed += not ok
        print(f"{'ok  ' if ok else 'FAIL'} {name}: {got} error(s), expected {want}")
    print(f"self-test: {len(runs) - failed}/{len(runs)} passed")
    return 1 if failed else 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--enforce", action="store_true", help="exit 1 on any finding")
    ap.add_argument("--root", default=".")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    files = tracked_files(Path(args.root))
    print(f"SUBJECTS={len(files)}")
    errors = evaluate(files, KNOWN_PLAINTEXT_LISTENERS, KNOWN_PLAINTEXT_NETPOLS)
    print(f"openbao-tls-only: scanned {len(files)} file(s), {len(errors)} finding(s), "
          f"{len(KNOWN_PLAINTEXT_LISTENERS)} declared plaintext listener(s), "
          f"{len(KNOWN_PLAINTEXT_NETPOLS)} declared legacy netpol(s)")
    for e in errors:
        print(f"::error::{e}")
    return 1 if (errors and args.enforce) else 0


if __name__ == "__main__":
    sys.exit(main())
