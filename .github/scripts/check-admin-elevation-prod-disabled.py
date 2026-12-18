#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""JIT admin elevation into the legal roles is OFF everywhere except the declared sandbox manifests.

WHY (ADR-0406 D5)

`openbank.authz.admin-elevation.enabled` lets an ADMIN take over the ADR-0397 legal roles for a
fixed TTL. It is ON in the sandbox and must never be on in production.

FAIL CLOSED, NOT A SYNTAX LIST. An earlier version of this gate enumerated the ways to set the
flag (env entries, application.yaml, a `%prod` block) and was bypassed by every spelling it did not
enumerate: a `%prod.`-prefixed flat key, application.properties, a `_PROD_` env var, `-D` in
JAVA_TOOL_OPTIONS, a whitespace-separated properties line, a value-only JSON6902 patch, a
`*.yaml.tpl`. So now:

  (a) Every text file in the repository is scanned for the flag in ANY spelling: dotted,
      env-var (`OPENBANK_AUTHZ_ADMIN_ELEVATION_ENABLED`), profile-prefixed (`%x.` / `_X_`) or
      inside `-D`, case-insensitive, `.`/`_`/`-` interchangeable. Wherever it is ASSIGNED a value
      (`=`, `:`, ` to `, a leading-key whitespace separator, a `${VAR:default}`, or as the `name`
      of an env entry), that value must be literally `false`; anything else is a finding. Merely
      naming it (prose, a `flag:` declaration) is not an assignment. Parsed YAML/JSON is also
      flattened, so the nested `openbank: authz: admin-elevation: enabled:` form (and any partial
      nesting, under any `%profile`) obeys the same literal-false rule.
  (b) A JSON6902 patch that targets an env `value` by index (`.../env/N/value`) in any file that
      concerns a service declaring the flag is a finding: it can flip the flag without naming it.
  (c) Every declared sandbox manifest must exist (a renamed one would leave the allow-list empty).

Exempt: the declared sandbox manifests, this gate (its self-test fixtures live in it), and
`src/test/` trees, which never ship. The service additionally refuses to boot with elevation on
unless `openbank.deployment.environment` is `sandbox` (AdminElevationSettings), the runtime
backstop for anything a static scan cannot see.

A run that finds no service config declaring the flag fails: it would be green about nothing.

Usage:
  check-admin-elevation-prod-disabled.py [--root .]
  check-admin-elevation-prod-disabled.py --self-test
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
import tempfile
from pathlib import Path

import yaml

from gatelib import subjects

RULES = "openbank-libs/governance/rules.yaml"
ENV = "OPENBANK_AUTHZ_ADMIN_ELEVATION_ENABLED"
PROP = "openbank.authz.admin-elevation.enabled"
SELF = ".github/scripts/check-admin-elevation-prod-disabled.py"
SEP = r"[._-]"
CORE = SEP.join(["openbank", "authz", "admin", "elevation", "enabled"])
# Any spelling of the flag; a `%profile.` / `_PROFILE_` prefix needs no special case because the
# core still matches inside it.
SPELLING = re.compile(rf"(?:(?<=-D)|(?<![A-Za-z0-9])){CORE}(?![A-Za-z0-9])", re.I)
# A whole flattened key that IS the flag, optionally under a profile.
KEY = re.compile(rf"(?:%[\w,-]+{SEP}|_[A-Za-z0-9]+_)*{CORE}", re.I)
FALSE = re.compile(r"""^\s*(["'`]?)(false|\$\{[^}]*:\s*false\s*\})\1(?=$|[\s,;}\])\\])""", re.I)
COMMENT = ("#", "//", "--", "/*", "*", "!", "<!--", ";")
ASSIGN = re.compile(r"^\s*(?:[:=]|to\s)")
KEY_POSITION = re.compile(r"^\s*(?:-\s+)?(?:export\s+)?(?:-D)?(?:%[\w,-]+\.|_[A-Za-z0-9]+_)?$", re.I)
NAME_POSITION = re.compile(r"""(?:^|[\s{,(\-])["']?name["']?\s*[:=]\s*["']?(?:_[A-Za-z0-9]+_|%[\w,-]+\.)?$""")
# A JSON6902 operation path (YAML or JSON form) addressing an env entry's value by index.
ENV_INDEX_PATCH = re.compile(
    r"""(?:^\s*(?:-\s*)?["']?path["']?\s*:\s*["']?|"path"\s*:\s*")[^\s"']*/env/\d+/value\b""", re.M)
NESTED_KEY = re.compile(r"admin-elevation(?:\.enabled)?[\"']?\s*:", re.I)
MAX_BYTES = 5_000_000
MAX_DEPTH = 64


def literally_false(value) -> bool:
    if value is False:
        return True
    if value is None or isinstance(value, (bool, dict, list, int, float)):
        return False
    return bool(FALSE.match(str(value)))


def flatten(node, path: str = "", depth: int = 0, out: list | None = None) -> list:
    """(dotted key, value) for every leaf, plus env entries {name, value} as (name, value)."""
    out = [] if out is None else out
    if depth > MAX_DEPTH:
        out.append((PROP, "<too deep>"))  # fail closed
        return out
    if isinstance(node, dict):
        name = node.get("name")
        if isinstance(name, str) and KEY.fullmatch(name.strip()):
            out.append((name, node["valueFrom"] if "valueFrom" in node else node.get("value", False)))
        for key, value in node.items():
            child = f"{path}.{key}" if path else str(key)
            if isinstance(value, (dict, list)):
                flatten(value, child, depth + 1, out)
            else:
                out.append((child, value))
                if isinstance(value, str) and "\n" in value:
                    for doc in parse_documents(value) or []:
                        flatten(doc, "", depth + 1, out)
    elif isinstance(node, list):
        for item in node:
            flatten(item, path, depth + 1, out)
    return out


def parse_documents(text: str) -> list | None:
    try:
        return [d for d in yaml.safe_load_all(text) if d is not None]
    except yaml.YAMLError:
        return None


def structured_findings(text: str) -> list[str]:
    """Literal-false rule over parsed YAML/JSON, catching nested and partially nested keys."""
    docs = parse_documents(text)
    if docs is None:
        # Not YAML. Fail closed only where it LOOKS like a nested YAML key for the flag.
        if re.search(r"^\s*[\"']?admin-elevation(?:\.enabled)?[\"']?\s*:", text, re.M | re.I):
            return ["unparseable file with a nested admin-elevation key"]
        return []
    found = []
    for doc in docs:
        for key, value in flatten(doc):
            if KEY.fullmatch(str(key).strip()) and not literally_false(value):
                found.append(f"{key} = {value!r}")
    return found


def env_entry_value(lines: list[str], i: int) -> str | None:
    """The `value:`/`valueFrom` of the env-list item around line i (either order), or None."""
    same = re.search(r"\bvalue(From)?\s*:\s*(.*)", lines[i])
    if same:
        return "valueFrom" if same.group(1) else same.group(2)
    item_indent = None
    j = i
    while j >= 0 and i - j <= 6:  # back to the item start
        stripped = lines[j].lstrip()
        if stripped.startswith("-"):
            item_indent = len(lines[j]) - len(stripped)
            break
        j -= 1
    lo = j if item_indent is not None else i
    k = lo
    while k < len(lines) and k - lo <= 8:
        line = lines[k]
        stripped = line.lstrip()
        if k > lo and stripped and not stripped.startswith("#"):
            indent = len(line) - len(stripped)
            if item_indent is not None and (indent <= item_indent):
                break
        m = re.search(r"\bvalue(From)?\s*:\s*(.*)", line)
        if m and not stripped.startswith("#"):
            return "valueFrom" if m.group(1) else m.group(2)
        k += 1
    return None


def textual_findings(text: str) -> list[str]:
    found = []
    lines = text.replace("\\n", "\n").splitlines()
    for i, raw in enumerate(lines):
        line = raw.rstrip()
        if line.lstrip().startswith(COMMENT) and not line.lstrip().startswith("-D"):
            continue
        for m in SPELLING.finditer(line):
            before, rest = line[: m.start()], line[m.end():]
            rest_unquoted = rest.lstrip("\"'`")
            if re.search(r"\$\{\s*$", before):  # ${FLAG:default} / ${FLAG}
                if rest.startswith("}") or literally_false(rest[1:] and "${x" + rest):
                    continue
                found.append(f"line {i + 1}: default of {m.group(0)} is not literally false")
            elif ASSIGN.match(rest_unquoted):
                value = re.sub(r"^\s*(?:[:=]|to\s)\s*", "", rest_unquoted)
                if not literally_false(value):
                    found.append(f"line {i + 1}: {m.group(0)} assigned {value.strip()[:40]!r}")
            elif KEY_POSITION.match(before) and re.match(r"^[ \t]+\S", rest_unquoted):
                value = rest_unquoted.strip()
                if not literally_false(value):
                    found.append(f"line {i + 1}: {m.group(0)} set (whitespace separator) to {value[:40]!r}")
            elif NAME_POSITION.search(before):
                d = re.search(r"defaultValue\s*=\s*(\S+?)\s*[,)]", rest)
                value = d.group(1) if d else env_entry_value(lines, i)
                if value is not None and not literally_false(value.strip().rstrip("},")):
                    found.append(f"line {i + 1}: env entry {m.group(0)} has value {value.strip()[:40]!r}")
            # otherwise: the flag is merely named (prose, a `flag:` declaration)
    return found


def text_files(root: Path) -> list[Path]:
    try:
        out = subprocess.run(
            ["git", "-C", str(root), "ls-files", "-co", "--exclude-standard", "-z"],
            check=True, capture_output=True,
        ).stdout.decode()
        rels = [r for r in out.split("\0") if r]
        if rels:
            return [root / r for r in rels]
    except (OSError, subprocess.CalledProcessError):
        pass
    return [p for p in root.rglob("*") if ".git" not in p.parts]


def read_text(path: Path) -> str | None:
    try:
        if not path.is_file() or path.is_symlink() or path.stat().st_size > MAX_BYTES:
            return None
        data = path.read_bytes()
    except OSError:
        return None
    if b"\0" in data[:8192]:
        return None
    return data.decode("utf-8", errors="replace")


def service_slug(config: Path, root: Path) -> str:
    module = config.relative_to(root).parts[0]
    return re.sub(r"^openbank-|-service$", "", module)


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

    files = text_files(root)
    declaring: set[str] = set()
    declared = 0
    for cfg in sorted(f for f in files if re.fullmatch(
            r"openbank-[^/]+/src/main/resources/application\.(ya?ml|properties)",
            f.relative_to(root).as_posix())):
        text = read_text(cfg) or ""
        if SPELLING.search(text) or re.search(r"^\s*[\"']?admin[-_]elevation[\"']?\s*:", text, re.M | re.I):
            declared += 1
            declaring.add(service_slug(cfg, root))
    if declared == 0:
        findings.append(f"no service application.yaml/.properties declares {PROP}: the gate would check nothing")

    for path in files:
        rel = path.relative_to(root).as_posix()
        if rel in sandbox or rel == SELF or "/src/test/" in f"/{rel}":
            continue
        text = read_text(path)
        if text is None:
            continue
        low = text.lower()
        hits: list[str] = []
        if "elevation" in low and SPELLING.search(text):
            hits += textual_findings(text)
        # YAML keys are matched verbatim by SmallRye (only env names are normalised), so the nested
        # form needs the hyphenated segment as a key somewhere in the text.
        if "admin-elevation" in low and NESTED_KEY.search(text):
            hits += structured_findings(text)
        if declaring and "/env/" in text and ENV_INDEX_PATCH.search(text):
            context = text
            for sib in ("kustomization.yaml", "kustomization.yml", "Kustomization"):
                context += read_text(path.parent / sib) or ""
            if any(slug in context for slug in declaring):
                hits.append("JSON6902 patch targets an env value by index in a deployment of a service declaring the flag")
        for hit in dict.fromkeys(hits):
            findings.append(f"{rel}: {hit} (not in admin_elevation.sandbox_manifests)")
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
    sb = {"openbank-infra/gitops/sandbox.yaml": sandbox}
    app_props = "openbank-x-service/src/main/resources/application.properties"
    kz = "openbank-infra/gitops/overlays/prod/x/kustomization.yaml"
    cases = [
        ("clean tree passes", rules, app_ok, sb, 0),
        ("default true fails", rules,
         {"openbank": {"authz": {"admin-elevation": {"enabled": "${X:true}"}}}}, sb, 1),
        ("%prod profile enabling fails", rules,
         {**app_ok, "%prod": {"openbank": {"authz": {"admin-elevation": {"enabled": True}}}}}, sb, 1),
        ("undeclared prod manifest enabling (flow style) fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml": sandbox}, 1),
        ("undeclared manifest enabling (block style) fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml": f"env:\n  - name: {ENV}\n    value: 'true'\n"}, 1),
        ("undeclared manifest with false passes", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml": f'env:\n  - {{name: {ENV}, value: "false"}}\n'}, 0),
        ("ConfigMap data consumed via envFrom fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/cm.yaml": f'apiVersion: v1\nkind: ConfigMap\ndata:\n  {ENV}: "true"\n'}, 1),
        ("env name, comment line, then value fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml": f'env:\n  - name: {ENV}\n    # flip for debugging\n    value: "true"\n'}, 1),
        ("env value BEFORE name in an unparseable template fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.txt": f'env:\n  - value: "on"\n    name: {ENV}\n  - {{\n'}, 1),
        ("env valueFrom fails closed", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml":
          f"env:\n  - name: {ENV}\n    valueFrom: {{configMapKeyRef: {{name: a, key: b}}}}\n"}, 1),
        ("embedded application.yaml with the nested key fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/cfg.yaml":
          "kind: ConfigMap\ndata:\n  application.yaml: |\n    openbank:\n      authz:\n        admin-elevation:\n          enabled: true\n"}, 1),
        ("partially nested key fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/cfg.yaml": "openbank.authz:\n  admin-elevation.enabled: yes\n"}, 1),
        ("embedded application.properties fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/cfg.yaml": f"kind: ConfigMap\ndata:\n  application.properties: |\n    {PROP}=true\n"}, 1),
        ("second YAML document enabling fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/multi.yaml": f"kind: A\n---\nenv:\n  - {{name: {ENV}, value: true}}\n"}, 1),
        ("unparseable file naming the flag fails closed", rules, app_ok,
         {**sb, "openbank-infra/gitops/bad.yaml": f"env: [{{name: {ENV}, value: on\n"}, 1),
        ("application.yaml default `enabled: 1` fails", rules,
         {"openbank": {"authz": {"admin-elevation": {"enabled": 1}}}}, sb, 1),
        ("env value: 1 (int) fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml": f"env:\n  - name: {ENV}\n    value: 1\n"}, 1),
        ("env value: \"Y\" fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml": f'env:\n  - name: {ENV}\n    value: "Y"\n'}, 1),
        ("full Deployment with env deep in the pod template fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/deploy.yaml": DEPLOYMENT}, 1),
        ("copy of the real sandbox manifest at a non-allowlisted path fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod/legal-process-service.yaml": REAL_SANDBOX}, 1),
        ("absurdly deep nesting fails closed", rules, app_ok,
         {**sb, "openbank-infra/gitops/deep.yaml": "a:\n" + "".join("  " * (i + 1) + "a:\n" for i in range(70))
          + "  " * 72 + "admin-elevation:\n" + "  " * 73 + "enabled: \"false\"\n"}, 1),
        ("missing declared sandbox manifest fails", rules, app_ok, {}, 1),
        ("no application.yaml declares the flag fails", rules, {"quarkus": {}}, sb, 1),
        # The seven bypasses of the earlier, syntax-enumerating gate: each must fail.
        ("bypass 1a: %prod.-prefixed flat key in application.yaml fails", rules,
         {**app_ok, f"%prod.{PROP}": True}, sb, 1),
        ("bypass 1b: \"%prod\": {flat.key: true} in application.yaml fails", rules,
         {**app_ok, "%prod": {PROP: True}}, sb, 1),
        ("bypass 1c: plain top-level flat key in application.yaml fails", rules,
         {**app_ok, PROP: "true"}, sb, 1),
        ("bypass 2: service application.properties enabling fails", rules, app_ok,
         {**sb, app_props: f"quarkus.http.port=8080\n{PROP}=true\n"}, 1),
        ("bypass 3: profile env var _PROD_..._ENABLED fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml": f'env:\n  - {{name: _PROD_{ENV}, value: "true"}}\n'}, 1),
        ("bypass 4a: JAVA_TOOL_OPTIONS -D fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml":
          f'env:\n  - {{name: JAVA_TOOL_OPTIONS, value: "-Xmx1g -D{PROP}=true"}}\n'}, 1),
        ("bypass 4b: JAVA_OPTS -D in a Dockerfile fails", rules, app_ok,
         {**sb, "openbank-x-service/Dockerfile": f'ENV JAVA_OPTS="-D{PROP}=true -Dother=1"\n'}, 1),
        ("bypass 5: properties line with whitespace separator fails", rules, app_ok,
         {**sb, app_props: f"{PROP} true\n"}, 1),
        ("bypass 6: JSON6902 value-only env patch fails", rules, app_ok,
         {**sb, kz: "resources: [../../../components/x]\npatches:\n  - target: {kind: Deployment, name: x-service}\n"
          "    patch: |-\n      - op: replace\n        path: /spec/template/spec/containers/0/env/12/value\n"
          "        value: \"true\"\n"}, 1),
        ("bypass 6 (JSON patch file) fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/overlays/prod/x/patch.json":
          '[{"op": "replace", "path": "/spec/template/spec/containers/0/env/12/value", "value": "true"}]',
          kz: "resources: [../../../components/x]\n"}, 1),
        ("bypass 7: *.yaml.tpl fails", rules, app_ok,
         {**sb, "openbank-infra/gitops/prod.yaml.tpl": f'env:\n  - {{name: {ENV}, value: "{{{{ .on }}}}"}}\n'}, 1),
        # What must stay clean.
        ("literal false in every spelling passes", rules, app_ok,
         {**sb, app_props: f"{PROP}=false\n%prod.{PROP} false\n",
          "openbank-infra/gitops/p.yaml": f'env:\n  - {{name: _PROD_{ENV}, value: "false"}}\n'
          f'  - {{name: JAVA_OPTS, value: "-D{PROP}=false -Xmx1g"}}\n'}, 0),
        ("naming the flag in prose or a flag: declaration passes", rules, app_ok,
         {**sb, "docs/x.md": f"`{PROP}` defaults to `false`. Off unless {PROP}.\n",
          "openbank-libs/governance/other.yaml": f"admin_elevation_ref:\n  flag: {PROP}\n"}, 0),
        ("an index env patch for an unrelated service passes", rules, app_ok,
         {**sb, "openbank-infra/gitops/overlays/prod/y/kustomization.yaml":
          "resources: [../../../components/y]\npatches:\n  - patch: |-\n      - op: replace\n"
          "        path: /spec/template/spec/containers/0/env/1/value\n        value: \"1\"\n"}, 0),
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
            ok = got == expect and (expect == 1 or declared >= 1)
            failed += 0 if ok else 1
            print(f"{'ok  ' if ok else 'FAIL'} {name} (expected {'findings' if expect else 'clean'})")
            if not ok:
                for f in findings:
                    print(f"       {f}")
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
