#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""JIT admin elevation into the legal roles is OFF everywhere except the declared sandbox manifests.

WHY (ADR-0406 D5)

`openbank.authz.admin-elevation.enabled` lets an ADMIN take over the ADR-0397 legal roles for a
fixed TTL. It is ON in the sandbox and must never be on in production. Three ways that breaks with
no test going red:

  1. A service's application.yaml defaults the flag to true (or a `%prod` profile sets it), so
     every deployment that does not override it is elevated-capable.
  2. A gitops manifest that is NOT a declared sandbox manifest sets the env var
     OPENBANK_AUTHZ_ADMIN_ELEVATION_ENABLED (or the property) to true.
  3. A declared sandbox manifest is renamed or deleted, so the allow-list names nothing and a new
     copy of the deployment enables it unseen.

A run that finds no application.yaml declaring the flag fails: it would be green about nothing.

Usage:
  check-admin-elevation-prod-disabled.py [--root .]
  check-admin-elevation-prod-disabled.py --self-test
"""
from __future__ import annotations

import argparse
import re
import sys
import tempfile
from pathlib import Path

import yaml

RULES = "openbank-libs/governance/rules.yaml"
ENV = "OPENBANK_AUTHZ_ADMIN_ELEVATION_ENABLED"
PROP = "openbank.authz.admin-elevation.enabled"
TRUE = {"true", "yes", "on", "1"}

# `- {name: X, value: "true"}` flow style, or `- name: X` followed by `value: true` on the next line.
FLOW_RE = re.compile(r"name:\s*" + ENV + r"\s*,\s*value:\s*[\"']?([A-Za-z0-9]+)")
BLOCK_RE = re.compile(r"name:\s*" + ENV + r"\s*\n\s*value:\s*[\"']?([A-Za-z0-9]+)")
PROP_RE = re.compile(re.escape(PROP) + r"\s*[=:]\s*[\"']?([A-Za-z0-9]+)")
DEFAULT_RE = re.compile(r"^\$\{[A-Z0-9_]+:(.*)\}$")


def flag_value(node) -> object:
    try:
        return node["openbank"]["authz"]["admin-elevation"]["enabled"]
    except (KeyError, TypeError):
        return None


def effective_default(value) -> str:
    text = str(value).strip().lower()
    m = DEFAULT_RE.match(str(value).strip())
    if m:
        return m.group(1).strip().lower()
    if text.startswith("${"):
        return ""  # an expression with no default: resolves to nothing, i.e. not true
    return text


def check(root: Path) -> list[str]:
    findings: list[str] = []
    rules = yaml.safe_load((root / RULES).read_text())
    block = rules.get("admin_elevation") or {}
    sandbox = set(block.get("sandbox_manifests") or [])
    if not sandbox:
        findings.append(f"{RULES}: admin_elevation.sandbox_manifests is empty")
    for path in sorted(sandbox):
        if not (root / path).is_file():
            findings.append(f"{path}: declared sandbox manifest does not exist")

    declared = 0
    for app in sorted(root.glob("openbank-*/src/main/resources/application.yaml")):
        doc = yaml.safe_load(app.read_text()) or {}
        rel = app.relative_to(root).as_posix()
        value = flag_value(doc)
        if value is not None:
            declared += 1
            if effective_default(value) in TRUE:
                findings.append(f"{rel}: {PROP} defaults to true (must default to false)")
        for profile, body in doc.items():
            if isinstance(profile, str) and profile.startswith("%") and "prod" in profile:
                pv = flag_value(body)
                if pv is not None and effective_default(pv) in TRUE:
                    findings.append(f"{rel}: profile {profile} enables {PROP}")
    if declared == 0:
        findings.append(f"no application.yaml declares {PROP}: the gate would check nothing")

    for manifest in sorted(root.glob("openbank-infra/**/*")):
        if not manifest.is_file() or manifest.suffix not in {".yaml", ".yml", ".properties", ".env"}:
            continue
        rel = manifest.relative_to(root).as_posix()
        text = manifest.read_text(errors="replace")
        values = FLOW_RE.findall(text) + BLOCK_RE.findall(text) + PROP_RE.findall(text)
        if any(v.lower() in TRUE for v in values) and rel not in sandbox:
            findings.append(f"{rel}: enables admin elevation but is not in admin_elevation.sandbox_manifests")
    return findings


def self_test() -> int:
    rules = {"admin_elevation": {"sandbox_manifests": ["openbank-infra/gitops/sandbox.yaml"]}}
    app_ok = {"openbank": {"authz": {"admin-elevation": {"enabled": "${OPENBANK_AUTHZ_ADMIN_ELEVATION_ENABLED:false}"}}}}
    sandbox = f'env:\n  - {{name: {ENV}, value: "true"}}\n'
    cases = [
        ("clean tree passes", rules, app_ok, {"openbank-infra/gitops/sandbox.yaml": sandbox}, 0),
        ("default true fails", rules,
         {"openbank": {"authz": {"admin-elevation": {"enabled": "${X:true}"}}}},
         {"openbank-infra/gitops/sandbox.yaml": sandbox}, 1),
        ("%prod profile enabling fails", rules,
         {**app_ok, "%prod": {"openbank": {"authz": {"admin-elevation": {"enabled": True}}}}},
         {"openbank-infra/gitops/sandbox.yaml": sandbox}, 1),
        ("undeclared prod manifest enabling (flow style) fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox, "openbank-infra/gitops/prod.yaml": sandbox}, 1),
        ("undeclared manifest enabling (block style) fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/prod.yaml": f"env:\n  - name: {ENV}\n    value: 'true'\n"}, 1),
        ("undeclared manifest with false passes", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/prod.yaml": f'env:\n  - {{name: {ENV}, value: "false"}}\n'}, 0),
        ("missing declared sandbox manifest fails", rules, app_ok, {}, 1),
        ("no application.yaml declares the flag fails", rules, {"quarkus": {}},
         {"openbank-infra/gitops/sandbox.yaml": sandbox}, 1),
    ]
    failed = 0
    for name, r, app, files, expect in cases:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / RULES).parent.mkdir(parents=True)
            (root / RULES).write_text(yaml.safe_dump(r))
            app_path = root / "openbank-x-service/src/main/resources/application.yaml"
            app_path.parent.mkdir(parents=True)
            app_path.write_text(yaml.safe_dump(app))
            for rel, content in files.items():
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_text(content)
            got = 1 if check(root) else 0
            ok = got == expect
            failed += 0 if ok else 1
            print(f"{'ok  ' if ok else 'FAIL'} {name} (expected {'findings' if expect else 'clean'})")
    print(f"self-test: {len(cases) - failed}/{len(cases)} passed")
    return 1 if failed else 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    findings = check(Path(args.root))
    for f in findings:
        print(f"FAIL {f}")
    if findings:
        return 1
    print("admin elevation: off by default everywhere; enabled only in the declared sandbox manifests")
    return 0


if __name__ == "__main__":
    sys.exit(main())
