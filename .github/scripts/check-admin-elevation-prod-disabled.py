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
import sys
import tempfile
from pathlib import Path

import yaml

from gatelib import subjects

RULES = "openbank-libs/governance/rules.yaml"
ENV = "OPENBANK_AUTHZ_ADMIN_ELEVATION_ENABLED"
PROP = "openbank.authz.admin-elevation.enabled"
# Every spelling SmallRye Config converts to boolean true (case-insensitive).
TRUE = {"true", "yes", "y", "on", "1"}

DEFAULT_PREFIX = "${"
# Only a guard against pathological self-referencing nesting; hitting it is a FINDING (fail closed),
# never a silent "off". A real Deployment's env sits ~8 levels deep.
MAX_DEPTH = 64


def truthy(value) -> bool:
    """SmallRye semantics: any non-null, non-false scalar, rendered as text, in TRUE."""
    if value is None or value is False:
        return False
    if value is True:
        return True
    if isinstance(value, (dict, list)):
        return False
    return str(value).strip().strip("\"'").lower() in TRUE


def parse_documents(text: str) -> list | None:
    """Every YAML document in text, or None when it is not YAML at all."""
    try:
        return [d for d in yaml.safe_load_all(text) if d is not None]
    except yaml.YAMLError:
        return None


def parse_properties(text: str) -> dict[str, str]:
    """`key=value` / `key: value` lines (Java properties / dotenv), comments skipped."""
    out: dict[str, str] = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith(("#", "!")):
            continue
        for sep in ("=", ":"):
            if sep in line:
                key, _, value = line.partition(sep)
                out[key.strip()] = value.strip()
                break
    return out


def enables(node, depth: int = 0) -> bool:
    """True if this parsed structure turns elevation on by any route the platform would honour:
    an env entry {name: ENV, value: true}; a map key ENV (ConfigMap data consumed via envFrom,
    dotenv); the flat property key; the nested openbank.authz.admin-elevation.enabled path; or any
    string value that is itself a YAML or properties document doing one of those (an embedded
    application.yaml / application.properties in a ConfigMap)."""
    if depth > MAX_DEPTH:
        return True  # fail closed: too deep to decide is treated as enabling
    if isinstance(node, dict):
        if node.get("name") == ENV and truthy(node.get("value")):
            return True
        if truthy(flag_value(node)):
            return True
        for key, value in node.items():
            if key in (ENV, PROP) and truthy(value):
                return True
            if enables(value, depth + 1):
                return True
        return False
    if isinstance(node, list):
        return any(enables(item, depth + 1) for item in node)
    if isinstance(node, str) and ("\n" in node or "=" in node or ":" in node):
        if ENV not in node and PROP not in node and "admin-elevation" not in node:
            return False
        docs = parse_documents(node)
        if docs and any(enables(d, depth + 1) for d in docs if not isinstance(d, str)):
            return True
        props = parse_properties(node)
        return any(truthy(props.get(k)) for k in (ENV, PROP))
    return False


def flag_value(node) -> object:
    try:
        return node["openbank"]["authz"]["admin-elevation"]["enabled"]
    except (KeyError, TypeError):
        return None


def effective_default(value) -> str:
    """The value a `${VAR:default}` expression resolves to when VAR is unset; literals as-is."""
    text = str(value).strip()
    if value is True or value is False:
        return str(value).lower()
    if text.startswith(DEFAULT_PREFIX) and text.endswith("}"):
        _, sep, default = text[2:-1].partition(":")
        return default.strip().lower() if sep else ""  # no default: resolves to nothing, not true
    return text.lower()


def check(root: Path) -> tuple[list[str], int]:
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
            if truthy(effective_default(value)):
                findings.append(f"{rel}: {PROP} defaults to true (must default to false)")
        for profile, body in doc.items():
            if isinstance(profile, str) and profile.startswith("%") and "prod" in profile:
                pv = flag_value(body)
                if pv is not None and truthy(effective_default(pv)):
                    findings.append(f"{rel}: profile {profile} enables {PROP}")
    if declared == 0:
        findings.append(f"no application.yaml declares {PROP}: the gate would check nothing")
    # ADR-0406 slice 2: every service that honours the flag must declare it (defaulting false) in
    # its own application.yaml, so the default check above actually covers it.
    for service in block.get("services") or []:
        app = root / service / "src/main/resources/application.yaml"
        if not app.is_file():
            findings.append(f"{service}: listed in admin_elevation.services but has no application.yaml")
            continue
        if flag_value(yaml.safe_load(app.read_text()) or {}) is None:
            findings.append(f"{service}: listed in admin_elevation.services but does not declare {PROP}")

    for manifest in sorted(root.glob("openbank-infra/**/*")):
        if not manifest.is_file() or manifest.suffix not in {".yaml", ".yml", ".properties", ".env", ".json"}:
            continue
        rel = manifest.relative_to(root).as_posix()
        text = manifest.read_text(errors="replace")
        if ENV not in text and PROP not in text and "admin-elevation" not in text:
            continue  # cheap pre-filter only; the decision below is made on parsed content
        docs = parse_documents(text) if manifest.suffix in {".yaml", ".yml", ".json"} else None
        if docs is None:
            # Not YAML (properties/dotenv), or YAML that does not parse: never assume "off".
            on = enables(text) if manifest.suffix in {".properties", ".env"} else True
        else:
            on = any(enables(d) for d in docs)
        if on and rel not in sandbox:
            findings.append(f"{rel}: enables admin elevation (or cannot be parsed) but is not in admin_elevation.sandbox_manifests")
    return findings, declared


DEPLOYMENT = f"""apiVersion: apps/v1
kind: Deployment
metadata: {{name: x}}
spec:
  template:
    spec:
      containers:
        - name: app
          image: x
          env:
            - {{name: OTHER, value: "a"}}
            - name: {ENV}
              value: "true"
"""

REAL_SANDBOX_PATH = "openbank-infra/gitops/components/legal-process/legal-process-service.yaml"


def self_test() -> int:
    global REAL_SANDBOX
    real = Path(__file__).resolve().parents[2] / REAL_SANDBOX_PATH
    REAL_SANDBOX = real.read_text() if real.is_file() else DEPLOYMENT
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
        ("ConfigMap data consumed via envFrom fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/cm.yaml": f'apiVersion: v1\nkind: ConfigMap\ndata:\n  {ENV}: "true"\n'}, 1),
        ("env name, comment line, then value fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/prod.yaml": f'env:\n  - name: {ENV}\n    # flip for debugging\n    value: "true"\n'}, 1),
        ("embedded application.yaml with the nested key fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/cfg.yaml":
          "kind: ConfigMap\ndata:\n  application.yaml: |\n    openbank:\n      authz:\n        admin-elevation:\n          enabled: true\n"}, 1),
        ("embedded application.properties fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/cfg.yaml": f"kind: ConfigMap\ndata:\n  application.properties: |\n    {PROP}=true\n"}, 1),
        ("second YAML document enabling fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/multi.yaml": f"kind: A\n---\nenv:\n  - {{name: {ENV}, value: true}}\n"}, 1),
        ("unparseable file naming the flag fails closed", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/bad.yaml": f"env: [{{name: {ENV}\n"}, 1),
        ("application.yaml default `enabled: 1` fails", rules,
         {"openbank": {"authz": {"admin-elevation": {"enabled": 1}}}},
         {"openbank-infra/gitops/sandbox.yaml": sandbox}, 1),
        ("env value: 1 (int) fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/prod.yaml": f"env:\n  - name: {ENV}\n    value: 1\n"}, 1),
        ("env value: \"Y\" fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/prod.yaml": f'env:\n  - name: {ENV}\n    value: "Y"\n'}, 1),
        ("full Deployment with env deep in the pod template fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/deploy.yaml": DEPLOYMENT}, 1),
        ("copy of the real sandbox manifest at a non-allowlisted path fails", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/prod/legal-process-service.yaml": REAL_SANDBOX}, 1),
        ("absurdly deep nesting fails closed", rules, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-infra/gitops/deep.yaml": "a:\n" + "".join("  " * (i + 1) + "a:\n" for i in range(70))
          + "  " * 72 + f"{ENV}: \"false\"\n"}, 1),
        ("missing declared sandbox manifest fails", rules, app_ok, {}, 1),
        ("no application.yaml declares the flag fails", rules, {"quarkus": {}},
         {"openbank-infra/gitops/sandbox.yaml": sandbox}, 1),
        ("listed elevating service declaring the flag passes",
         {"admin_elevation": {**rules["admin_elevation"], "services": ["openbank-x-service"]}}, app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox}, 0),
        ("listed elevating service NOT declaring the flag fails",
         {"admin_elevation": {**rules["admin_elevation"], "services": ["openbank-x-service", "openbank-y-service"]}},
         app_ok,
         {"openbank-infra/gitops/sandbox.yaml": sandbox,
          "openbank-y-service/src/main/resources/application.yaml": "quarkus: {}\n"}, 1),
        ("listed elevating service with no application.yaml fails",
         {"admin_elevation": {**rules["admin_elevation"], "services": ["openbank-z-service"]}}, app_ok,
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
            findings, declared = check(root)
            got = 1 if findings else 0
            expected_declared = int(flag_value(app) is not None)
            ok = got == expect and declared == expected_declared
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
    findings, declared = check(Path(args.root))
    subjects(declared, "application.yaml files declaring the elevation flag")
    for f in findings:
        print(f"FAIL {f}")
    if findings:
        return 1
    print("admin elevation: off by default everywhere; enabled only in the declared sandbox manifests")
    return 0


if __name__ == "__main__":
    sys.exit(main())
