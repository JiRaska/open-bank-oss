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
LISTENER_RES = (
    re.compile(r"^\s*tls_disable\s*=\s*(?:1|true|\"(?:1|true)\")\s*(?:#.*)?$", re.IGNORECASE),
    re.compile(r"^\s*tlsDisable:\s*(?:true|\"true\")\s*(?:#.*)?$"),
)
SCOPE_PREFIXES = ("openbank-infra/gitops/",)
SCOPE_SUBSTRINGS = ("/src/main/",)
ADMIN_UI_SRC = "openbank-admin-ui/src/"
SKIP_SUFFIXES = (".md", ".png", ".jpg", ".svg", ".lock", ".json")

# Declared debt (#18710 phase 2 removes it): the plaintext 8200 listener stays until every client
# has been deployed onto the TLS listener 8203.
KNOWN_PLAINTEXT_LISTENERS: set[str] = {"openbank-infra/gitops/apps/openbao.yaml"}


def in_scope(path: str) -> bool:
    if path.endswith(SKIP_SUFFIXES):
        return False
    return (
        path.startswith(SCOPE_PREFIXES)
        or path.startswith(ADMIN_UI_SRC)
        or any(s in path for s in SCOPE_SUBSTRINGS)
    )


def scan(files: dict[str, str]) -> tuple[list[str], set[str]]:
    """Returns (client findings, files whose listener disables TLS)."""
    client: list[str] = []
    listeners: set[str] = set()
    for path, text in sorted(files.items()):
        if not in_scope(path):
            continue
        for n, line in enumerate(text.splitlines(), 1):
            if CLIENT_RE.search(line):
                client.append(f"{path}:{n}: plaintext OpenBao address: {line.strip()}")
            if any(r.match(line) for r in LISTENER_RES):
                listeners.add(path)
    return client, listeners


def evaluate(files: dict[str, str], known: set[str]) -> list[str]:
    client, listeners = scan(files)
    errors = list(client)
    errors += [f"{p}: OpenBao listener with TLS disabled (not declared in KNOWN_PLAINTEXT_LISTENERS)"
               for p in sorted(listeners - known)]
    errors += [f"{p}: STALE KNOWN_PLAINTEXT_LISTENERS entry — the listener no longer disables TLS; delete it"
               for p in sorted(known - listeners)]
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
        ("localhost out of scope", {"openbank-infra/gitops/c/a.yaml": "BAO_ADDR=http://127.0.0.1:8200\n"}, set(), 0),
        ("tls_disable undeclared", {bao: "  tls_disable     = 1\n"}, set(), 1),
        ("tls_disable true undeclared", {bao: 'tls_disable = "true"\n'}, set(), 1),
        ("chart tlsDisable undeclared", {bao: "          tlsDisable: true\n"}, set(), 1),
        ("tls_disable declared", {bao: "  tls_disable = 1\n"}, {bao}, 0),
        ("declared but paid off", {bao: '  tls_min_version = "tls13"\n'}, {bao}, 1),
        ("tls_disable = 0 is fine", {bao: "  tls_disable = 0\n  tlsDisable: false\n"}, set(), 0),
        ("comment mentioning it", {bao: "# never set tls_disable = 1 here\n"}, set(), 0),
    ]
    failed = 0
    for name, files, known, want in cases:
        got = len(evaluate(files, known))
        ok = got == want
        failed += not ok
        print(f"{'ok  ' if ok else 'FAIL'} {name}: {got} error(s), expected {want}")
    print(f"self-test: {len(cases) - failed}/{len(cases)} passed")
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
    errors = evaluate(files, KNOWN_PLAINTEXT_LISTENERS)
    print(f"openbao-tls-only: scanned {len(files)} file(s), {len(errors)} finding(s), "
          f"{len(KNOWN_PLAINTEXT_LISTENERS)} declared plaintext listener(s)")
    for e in errors:
        print(f"::error::{e}")
    return 1 if (errors and args.enforce) else 0


if __name__ == "__main__":
    sys.exit(main())
