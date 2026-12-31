#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""The admin-elevation switch and the sandbox label appear only in explicitly listed files.

DEFENCE IN DEPTH (ADR-0406 D5). The authoritative control is at runtime: a service refuses to boot
with elevation on unless `openbank.deployment-environment` is exactly `sandbox`
(AdminElevationSettings, @Startup). This gate makes a change to either setting visible in review.

It checks PRESENCE, NOT VALUE. Earlier versions interpreted the value in each syntax and every
review found another syntax. Now a file whose raw bytes mention either setting is a finding unless
its exact path is in ALLOW, with a reason. Comments, test trees and file types get no exemption.
Configuration files are also PINNED: the listed text must occur exactly once and nothing outside it
may mention a setting, so a changed, added, duplicated or profile-scoped line fails. An entry that
no longer matches is stale and fails. Every symlink, and every index-addressed env patch under
openbank-infra/ (it can flip a setting without naming it), is a finding unless listed.

The runtime control itself is held too: RUNTIME lists the @Startup annotation, the refusal and the
SANDBOX constant, each required exactly once outside comments. AdminElevationBootTest proves that
they work; this stops a change that removes them together with the test.

NOT COVERED, by this gate or by the runtime check: someone deliberately labelling production as
`sandbox` and enabling the flag there. Covered by the runtime check only, deliberately not chased here: names assembled at run time
(concatenation, template variables), other escapes and encodings (base64, YAML or JSON escapes not
undone below), compressed content, `envFrom` and any other reference to configuration that lives
outside this repository.

Usage: check-admin-elevation-prod-disabled.py [--root .] | --self-test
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
INTERCEPTOR = "openbank-libs-runtime/src/main/kotlin/com/openbank/libs/authz/AuthorizeInterceptor.kt"
INTERCEPTOR_PIN = '    @ConfigProperty(name = "authz.enforce", defaultValue = "true")\n    var enforce: Boolean = true\n'
ENV = "OPENBANK_AUTHZ_ADMIN_ELEVATION_ENABLED"
PROP = "openbank.authz.admin-elevation.enabled"
LABEL_ENV = "OPENBANK_DEPLOYMENT_ENVIRONMENT"
LABEL = "openbank.deployment-environment"
# Bytes patterns, so re.I folds ASCII only. `legal.admin-elevation` is the audit topic and action
# namespace, not the `authz` property; a longer token (admin-elevation-audit) is another name.
MENTION = re.compile(
    rb"""admin[-_.]elevation[-_."'\s]*enabled"""
    rb"""|(?<![\w/-])(?<!legal\.)admin-elevation(?![\w/-])"""
    rb"""|openbank[-_.]deployment[-_.]environment|deployment-environment""", re.I)
ENV_PATCH = re.compile(rb"/env/(\d+|-)")
ESCAPE = re.compile(rb"\\(?:u00|x)([0-9a-f]{2})", re.I)

MANIFEST = "openbank-infra/gitops/components/legal-process/legal-process-service.yaml"
SERVICE = "openbank-legal-process-service/src/main"
KOTLIN = f"{SERVICE}/kotlin/com/openbank/legalprocess/elevation/AdminElevationSettings.kt"
ACCOUNT_MANIFEST = "openbank-infra/gitops/components/accounts/account-service.yaml"
BALANCE_MANIFEST = "openbank-infra/gitops/components/balances/balance-service.yaml"
ACCOUNT = "openbank-account-service/src"
BALANCE = "openbank-balance-service/src"
ACCOUNT_KOTLIN = f"{ACCOUNT}/main/kotlin/com/openbank/account/infrastructure/elevation/AdminElevationSettings.kt"
BALANCE_KOTLIN = f"{BALANCE}/main/kotlin/com/openbank/balance/infrastructure/elevation/AdminElevationSettings.kt"
MANIFEST_PINS = (
    f'            - {{name: {ENV}, value: "true"}}\n',
    f"            - {{name: {LABEL_ENV}, value: sandbox}}\n",
)
KOTLIN_PINS = (
    '    @ConfigProperty(name = "authz.enforce", defaultValue = "true")\n    authzEnforced: Boolean,\n',
    f'    @ConfigProperty(name = "{PROP}", defaultValue = "false")\n    val enabled: Boolean,\n',
    f'    @ConfigProperty(name = "{LABEL}")\n    deploymentEnvironment: Optional<String>,\n',
)
# path -> (reason, pinned texts). No pins: the file cannot configure a deployment.
ALLOW: dict[str, tuple[str, tuple[str, ...]]] = {
    MANIFEST: ("the sandbox deployment, the only one that may enable elevation", (
        f'            - {{name: {ENV}, value: "true"}}\n',
        f"            - {{name: {LABEL_ENV}, value: sandbox}}\n",
    )),
    f"{SERVICE}/resources/application.yaml": ("declares the switch, off by default", (
        "    admin-elevation:\n"
        f"      enabled: ${{{ENV}:false}}\n"
        "      require-approval: ${OPENBANK_AUTHZ_ADMIN_ELEVATION_REQUIRE_APPROVAL:true}\n"
        "      ttl: PT60M\n"
        "\n"
        '"%test":\n',
        "\n  admin-elevation:\n    relay:\n      enabled: ${LEGAL_ADMIN_ELEVATION_RELAY_ENABLED:true}\n",
    )),
    KOTLIN: ("reads both settings; the runtime control", (
        '    @ConfigProperty(name = "authz.enforce", defaultValue = "true")\n    authzEnforced: Boolean,\n',
        f'    @ConfigProperty(name = "{PROP}", defaultValue = "false")\n    val enabled: Boolean,\n',
        '    @ConfigProperty(name = "openbank.authz.admin-elevation.require-approval", defaultValue = "true")\n',
        '    @ConfigProperty(name = "openbank.authz.admin-elevation.ttl", defaultValue = "PT60M")\n',
        '    @ConfigProperty(name = "openbank.authz.admin-elevation.restricted-ttl", defaultValue = "PT30M")\n',
        f'    @ConfigProperty(name = "{LABEL}")\n    deploymentEnvironment: Optional<String>,\n',
        '            "openbank.authz.admin-elevation.ttl must be in (0, $MAX_TTL]"\n',
    )),
    # ADR-0406 slice 2: account and balance verify an elevation against legal-process's record.
    ACCOUNT_MANIFEST: ("the sandbox deployment of protected-account actions", MANIFEST_PINS),
    BALANCE_MANIFEST: ("the sandbox deployment of legal funds release", MANIFEST_PINS),
    # The line after the block is pinned too, so a duplicate `enabled:` key cannot follow it.
    f"{ACCOUNT}/main/resources/application.yaml": ("declares account's switch, off by default", (
        f"    admin-elevation:\n      enabled: ${{{ENV}:false}}\n  account:\n",
    )),
    f"{BALANCE}/main/resources/application.yaml": ("declares balance's switch, off by default", (
        f"    admin-elevation:\n      enabled: ${{{ENV}:false}}\n  balance:\n",
    )),
    ACCOUNT_KOTLIN: ("reads both settings; account's runtime control", KOTLIN_PINS),
    BALANCE_KOTLIN: ("reads both settings; balance's runtime control", KOTLIN_PINS),
    f"{ACCOUNT}/test/kotlin/com/openbank/account/infrastructure/elevation/AdminElevationHttpIT.kt":
        ("test profile with elevation on", ()),
    f"{BALANCE}/test/kotlin/com/openbank/balance/infrastructure/elevation/AdminElevationHttpIT.kt":
        ("test profile with elevation on", ()),
    "openbank-legal-process-service/src/test/kotlin/com/openbank/legalprocess/elevation/"
    "AdminElevationApprovalHttpTest.kt": ("test profile with elevation and approval on", ()),
    "openbank-libs-runtime/src/main/kotlin/com/openbank/libs/authz/RemoteAdminElevation.kt":
        ("name of an identity attribute", ()),
    f"{ACCOUNT}/test/kotlin/com/openbank/account/infrastructure/elevation/AdminElevationBootTest.kt":
        ("starts the packaged service with each label", ()),
    f"{BALANCE}/test/kotlin/com/openbank/balance/infrastructure/elevation/AdminElevationBootTest.kt":
        ("starts the packaged service with each label", ()),
    f"{SERVICE}/kotlin/com/openbank/legalprocess/elevation/AdminElevationAugmentor.kt":
        ("name of an identity attribute", ()),
    INTERCEPTOR: ("name of an identity attribute", ()),
    ".github/scripts/check-admin-elevation-prod-disabled.py": ("this gate and its fixtures", ()),
    ".github/scripts/check-admin-elevation-actions.py": ("finds the services that configure elevation; sets nothing", ()),
    "docs/adr/0406-just-in-time-admin-elevation-into-legal-roles.md": ("the decision record", ()),
    f"{SERVICE}/resources/db/migration/V12__admin_legal_elevation.sql": ("rollback comment", ()),
    f"{SERVICE}/resources/openapi.yaml": ("endpoint description", ()),
    "openbank-legal-process-service/src/test/kotlin/com/openbank/legalprocess/elevation/"
    "AdminElevationHttpTest.kt": ("test profile with elevation on", ()),
    "openbank-legal-process-service/src/test/kotlin/com/openbank/legalprocess/elevation/"
    "AdminElevationBootTest.kt": ("starts the packaged service with each label", ()),
}
# Every service that can elevate -> its settings class declaration. Each must carry RUNTIME as well.
RUNTIME_CLASSES = {
    KOTLIN: "@Startup\n@ApplicationScoped\ninternal class AdminElevationSettings(\n",
    ACCOUNT_KOTLIN: "@Startup\n@ApplicationScoped\nclass AdminElevationSettings(\n",
    BALANCE_KOTLIN: "@Startup\n@ApplicationScoped\nclass AdminElevationSettings(\n",
}
RUNTIME = (
    '    init {\n'
    '        check(!enabled || authzEnforced) {\n'
    '            "admin elevation requires authz.enforce=true (ADR-0406)"\n'
    '        }\n'
    '        check(!enabled || deploymentEnvironment.orElse("") == SANDBOX) {\n',
    '        const val SANDBOX = "sandbox"\n',
)
# The restricted (tipping-off) scope exists in legal-process only: second person always, 30 minutes at most.
RESTRICTED_RUNTIME = (
    "    fun approvalRequired(restricted: Boolean): Boolean = restricted || requireApproval\n",
    "restrictedTtl <= MAX_RESTRICTED_TTL) {\n",
    "    fun ttlFor(restricted: Boolean): Duration = if (restricted) minOf(restrictedTtl, ttl) else ttl\n",
    "        val MAX_RESTRICTED_TTL: Duration = Duration.ofMinutes(30)\n",
)
SYMLINKS = {"AGENTS.md": "alias of CLAUDE.md"}


def tracked_files(root: Path) -> list[Path]:
    """Tracked plus new unignored files; everything on disk when root is not a git checkout."""
    done = subprocess.run(["git", "-C", str(root), "ls-files", "-co", "--exclude-standard", "-z"],
                          capture_output=True, check=False)
    if done.returncode == 0:
        return [root / name for name in sorted(set(done.stdout.decode().split("\0")) - {""})]
    return sorted(p for p in root.rglob("*") if p.is_symlink() or not p.is_dir())


def mentions(data: bytes) -> bool:
    """Raw match, then again with escapes, line continuations and NUL bytes (UTF-16) undone."""
    def found(text: bytes) -> bool:
        low = text.lower()  # cheap necessary condition first; the pattern alone is slow on a whole tree
        return (b"elevation" in low or (b"deployment" in low and b"environment" in low)) and bool(MENTION.search(text))

    if found(data):
        return True
    if b"\\" not in data and b"\0" not in data:
        return False
    plain = data.replace(b"\0", b"")
    plain = ESCAPE.sub(lambda m: bytes([int(m[1], 16)]), plain)
    plain = re.sub(rb"\\\r?\n[ \t]*", b"", plain).replace(b"\\n", b"\n").replace(b"\\", b"")
    return found(plain)


def check(root: Path, allow=None, symlinks=None) -> tuple[list[str], int]:
    allow = ALLOW if allow is None else allow
    symlinks = SYMLINKS if symlinks is None else symlinks
    findings, used = [], set()
    for path in tracked_files(root):
        rel = path.relative_to(root).as_posix()
        if path.is_symlink():
            used.add(rel)
            if rel not in symlinks:
                findings.append(f"{rel}: symlink is not in SYMLINKS")
            continue
        try:
            data = path.read_bytes()
        except OSError as e:
            findings.append(f"{rel}: cannot be read ({type(e).__name__}), so it cannot be cleared")
            continue
        if rel.startswith("openbank-infra/") and b"/env/" in data and ENV_PATCH.search(data):
            findings.append(f"{rel}: patches an env entry by index, which can flip a setting unnamed")
        if not mentions(data):
            continue
        if rel not in allow:
            findings.append(f"{rel}: mentions {PROP} or {LABEL} but is not in ALLOW")
            continue
        used.add(rel)
        pins = [p.encode() for p in allow[rel][1]]
        if rel.startswith("openbank-infra/") and not pins:
            findings.append(f"{rel}: an allowlisted deployable file must be pinned")
        rest = data
        for pin in pins:
            if data.count(pin) != 1:
                findings.append(f"{rel}: expected exactly once: {pin.decode().strip()!r}")
            rest = rest.replace(pin, b"\n")
        if pins and mentions(rest):
            findings.append(f"{rel}: mentions a setting outside its pinned text")
    findings += [f"{rel}: stale allowlist entry" for rel in sorted({*allow, *symlinks} - used)]

    for rel, declaration in RUNTIME_CLASSES.items():
        runtime = root / rel
        code = runtime.read_text(errors="replace") if runtime.is_file() else ""
        code = re.sub(r"/\*.*?\*/|//[^\n]*", "", code, flags=re.S)
        findings += [f"{rel}: runtime control changed, expected exactly once: {text.strip()!r}"
                     for text in (declaration, *RUNTIME, *(RESTRICTED_RUNTIME if rel == KOTLIN else ()))
                     if code.count(text) != 1]

    interceptor = (root / INTERCEPTOR).read_text(errors="replace") if (root / INTERCEPTOR).is_file() else ""
    interceptor = re.sub(r"/\*.*?\*/|//[^\n]*", "", interceptor, flags=re.S)
    if interceptor.count(INTERCEPTOR_PIN) != 1:
        findings.append(f"{INTERCEPTOR}: authorization enforcement default changed")

    rules = yaml.safe_load((root / RULES).read_text())
    declared = (rules.get("admin_elevation") or {}).get("sandbox_manifests") or []
    enabling = [rel for rel, (_, pins) in allow.items() if any(f'{ENV}, value: "true"' in p for p in pins)]
    if sorted(declared) != sorted(enabling):
        findings.append(f"{RULES}: sandbox_manifests {declared} differ from the enabling entries {enabling}")
    return findings, len(used & set(allow))


class Link(str):
    """A self-test fixture that is a symlink to this target."""


def self_test() -> int:
    repo = Path(__file__).resolve().parents[2]
    pinned = {rel: entry for rel, entry in ALLOW.items() if entry[1]}
    pinned[INTERCEPTOR] = ALLOW[INTERCEPTOR]
    clean = {rel: (repo / rel).read_text() for rel in pinned}
    clean[INTERCEPTOR] = (repo / INTERCEPTOR).read_text()
    clean[RULES] = yaml.safe_dump({"admin_elevation": {"sandbox_manifests": [MANIFEST, ACCOUNT_MANIFEST, BALANCE_MANIFEST]}})
    app = f"{SERVICE}/resources/application.yaml"
    account_app, balance_app = f"{ACCOUNT}/main/resources/application.yaml", f"{BALANCE}/main/resources/application.yaml"
    infra, new = "openbank-infra/gitops/", "openbank-x-service/src/main/resources/application"
    on, label = f'env:\n  - {{name: {ENV}, value: "true"}}\n', f"env:\n  - {{name: {LABEL_ENV}, value: sandbox}}\n"
    nested = "openbank:\n  authz:\n    admin-elevation:\n      enabled: true\n"
    patch = "- op: replace\n  path: /spec/template/spec/containers/0/env/12/value\n  value: 'true'\n"
    flip = lambda rel, old, to: {rel: clean[rel].replace(old, to)}  # noqa: E731
    bad = {
        # Every bypass found in review, in the order it was found.
        "nested key in another service": {f"{new}.yaml": nested},
        "default changed to true": flip(app, f"{ENV}:false", f"{ENV}:true"),
        "default replaced by a literal": flip(app, f"${{{ENV}:false}}", "1"),
        "%prod nested profile": flip(app, '"%test":\n', f'"%test":\n  a: 1\n"%prod":\n  {nested}'),
        "%prod. flat key": {app: clean[app] + f'"%prod.{PROP}": true\n'},
        "flat key under %prod": {app: clean[app] + f'"%prod":\n  {PROP}: true\n'},
        "top-level flat key": {app: clean[app] + f"{PROP}: true\n"},
        "duplicate key after the pinned one": flip(app, "      ttl: PT60M\n", "      ttl: PT60M\n      enabled: true\n"),
        "partially nested key": {f"{new}.yaml": "openbank.authz:\n  admin-elevation.enabled: yes\n"},
        "flow env entry": {f"{infra}p.yaml": on},
        "block env entry, value first": {f"{infra}p.yaml": f'env:\n  - value: "on"\n    name: {ENV}\n'},
        "env entry from a ConfigMap": {f"{infra}p.yaml": f"- name: {ENV}\n  valueFrom: {{configMapKeyRef: {{}}}}\n"},
        "ConfigMap data": {f"{infra}p.yaml": f'data:\n  {ENV}: "true"\n'},
        "embedded application.yaml": {f"{infra}p.yaml": "data:\n  a.yaml: |\n    " + nested.replace("\n", "\n    ")},
        "second YAML document": {f"{infra}p.yaml": f"kind: A\n---\n{on}"},
        "copy of the sandbox manifest": {f"{infra}prod/p.yaml": clean[MANIFEST]},
        "application.properties": {f"{new}.properties": f"{PROP}=true\n"},
        "whitespace-separated property": {f"{new}.properties": f"{PROP} true\n"},
        "_PROD_ env var": {f"{infra}p.yaml": on.replace(ENV, f"_PROD_{ENV}")},
        "-D in JAVA_TOOL_OPTIONS": {f"{infra}p.yaml": f"- {{name: JAVA_TOOL_OPTIONS, value: -D{PROP}=true}}\n"},
        "-D in a Dockerfile": {"openbank-x-service/Dockerfile": f'ENV JAVA_OPTS="-D{PROP}=true"\n'},
        "JSON6902 patch by index": {f"{infra}prod/kustomization.yaml": patch},
        "JSON6902 patch file": {f"{infra}prod/p.json": '[{"op":"add","path":"/spec/containers/0/env/-"}]'},
        "template extension": {f"{infra}p.yaml.tpl": on},
        "src/test path in infra": {"openbank-infra/src/test/p.yaml": on},
        "src/test path in a module": {"openbank-x-service/src/test/resources/a.properties": f"{PROP}=true\n"},
        "symlink to the sandbox manifest": {f"{infra}p.yaml": Link("components/legal-process/legal-process-service.yaml")},
        "symlink to a directory": {"openbank-infra/prod": Link("gitops")},
        "broken symlink": {f"{infra}p.yaml": Link("nowhere")},
        "file over 5 MB": {f"{infra}p.yaml": "# pad\n" * 900_000 + on},
        "NUL byte": {f"{new}.properties": f"a=\0\n{PROP}=true\n"},
        "UTF-16": {f"{new}.properties": f"{PROP}=true\n".encode("utf-16")},
        "symlink into a test tree": {f"{infra}p.yaml": Link("../../openbank-x-service/src/test/p.yaml"),
                                     "openbank-x-service/src/test/p.yaml": "a: 1\n"},
        "sandbox label in unparseable YAML": {f"{infra}p.yaml": label + "  - {{ .Values.x }\n"},
        "non-ASCII lookalike label": {f"{infra}p.yaml": label.replace("sandbox", "s\u0430ndbox")},
        "YAML tag before the key": {f"{infra}p.yaml": f"!!str {ENV}: true\n"},
        "YAML alias and explicit key": {f"{infra}p.yaml": f"? {PROP}\n: true\n*a : {ENV}\n"},
        # The inverted rule itself.
        "comment or literal false is still a mention": {f"{infra}p.yaml": f"# {ENV}\n"},
        "\\u escape": {f"{new}.properties": PROP.replace("-", "\\u002d") + "=true\n"},
        "sandbox label elsewhere": {f"{infra}p.yaml": label},
        "nested sandbox label": {f"{new}.yaml": "openbank:\n  deployment-environment: sandbox\n"},
        "changed label in the sandbox manifest": flip(MANIFEST, f"{LABEL_ENV}, value: sandbox", f"{LABEL_ENV}, value: prod"),
        "second env entry in the sandbox manifest": {MANIFEST: clean[MANIFEST] + on},
        "code default changed to true": flip(KOTLIN, 'enabled", defaultValue = "false"', 'enabled", defaultValue = "true"'),
        "pinned line removed": flip(MANIFEST, f"            - {{name: {LABEL_ENV}, value: sandbox}}\n", ""),
        "pinned line repeated": {MANIFEST: clean[MANIFEST] + ALLOW[MANIFEST][1][0]},
        # Slice 2: the same holes in the two services that verify an elevation remotely.
        "account default changed to true": flip(account_app, f"{ENV}:false", f"{ENV}:true"),
        "balance duplicate key after the pinned one": flip(
            balance_app, f"{ENV}:false}}\n", f"{ENV}:false}}\n      enabled: true\n"),
        "account label removed": flip(ACCOUNT_MANIFEST, MANIFEST_PINS[1], ""),
        "balance label changed": flip(BALANCE_MANIFEST, "value: sandbox}", "value: production}"),
        "account code default changed to true": flip(
            ACCOUNT_KOTLIN, 'enabled", defaultValue = "false"', 'enabled", defaultValue = "true"'),
        "balance stops reading the label": flip(BALANCE_KOTLIN, KOTLIN_PINS[-1], ""),
        "rules.yaml omits a slice 2 manifest": {
            RULES: f"admin_elevation: {{sandbox_manifests: [{MANIFEST}, {ACCOUNT_MANIFEST}]}}\n"},
        "runtime: checks moved to an uncalled method": flip(
            ACCOUNT_KOTLIN, "    init {\n", "    private fun neverCalled() {\n"),
        "runtime: legal enforcement guard removed": flip(KOTLIN, 'check(!enabled || authzEnforced)', 'check(true)'),
        "runtime: account enforcement guard removed": flip(ACCOUNT_KOTLIN, 'check(!enabled || authzEnforced)', 'check(true)'),
        "runtime: balance enforcement guard weakened": flip(BALANCE_KOTLIN, 'check(!enabled || authzEnforced)', 'check(enabled || authzEnforced)'),
        "runtime: enforcement property removed": flip(ACCOUNT_KOTLIN, '    @ConfigProperty(name = "authz.enforce", defaultValue = "true")\n', ''),
        "runtime: interceptor enforcement default changed": flip(
            "openbank-libs-runtime/src/main/kotlin/com/openbank/libs/authz/AuthorizeInterceptor.kt",
            '@ConfigProperty(name = "authz.enforce", defaultValue = "true")', '@ConfigProperty(name = "authz.enforce", defaultValue = "false")'),
        "runtime: account @Startup removed": flip(ACCOUNT_KOTLIN, "@Startup\n", ""),
        "runtime: balance refusal removed": flip(BALANCE_KOTLIN, 'deploymentEnvironment.orElse("") == SANDBOX', "true"),
        "runtime: balance SANDBOX constant changed": flip(BALANCE_KOTLIN, 'SANDBOX = "sandbox"', 'SANDBOX = "prod"'),
        "runtime: account refusal folds case": flip(ACCOUNT_KOTLIN, 'orElse("") ==', 'orElse("").lowercase() =='),
        "runtime: @Startup removed": flip(KOTLIN, "@Startup\n", ""),
        "runtime: @Startup commented out": flip(KOTLIN, "@Startup\n", "// @Startup\n"),
        "runtime: refusal removed": flip(KOTLIN, 'deploymentEnvironment.orElse("") == SANDBOX', "true"),
        "runtime: refusal folds case": flip(KOTLIN, 'orElse("") ==', 'orElse("").lowercase() =='),
        "runtime: refusal inside a comment": {KOTLIN: clean[KOTLIN].replace("    init {\n", "    init {\n/*\n").replace("        check(!ttl", "*/\n        check(!ttl")},
        "runtime: SANDBOX constant changed": flip(KOTLIN, 'SANDBOX = "sandbox"', 'SANDBOX = "production"'),
        "runtime: restricted approval follows the flag": flip(KOTLIN, "= restricted || requireApproval", "= requireApproval"),
        "runtime: restricted cap raised": flip(
            KOTLIN, "MAX_RESTRICTED_TTL: Duration = Duration.ofMinutes(30)", "MAX_RESTRICTED_TTL: Duration = Duration.ofMinutes(60)"),
        "runtime: restricted cap not checked": flip(KOTLIN, "restrictedTtl <= MAX_RESTRICTED_TTL", "restrictedTtl <= MAX_TTL"),
        "runtime: restricted TTL ignored": flip(KOTLIN, "if (restricted) minOf(restrictedTtl, ttl) else ttl", "ttl"),
        "stale entry: file gone": {app: None},
        "stale entry: no mention left": {app: "a: 1\n"},
        "unpinned allowlist entry in infra": {f"{infra}p.yaml": on},
        "rules.yaml lists another manifest": {RULES: "admin_elevation: {sandbox_manifests: [x.yaml]}\n"},
    }
    good = {
        "pinned files as committed": {},
        "related names": {f"{infra}p.yaml": "topic: openbank.legal.admin-elevation.audit-chain\n"
                                            "channel: admin-elevation-audit-in\nadmin_elevation: {ttl_minutes: 60}\n"},
        "unrelated binary and large files": {"openbank-infra/x.bin": b"\0\1\\", f"{infra}big.yaml": "# pad\n" * 900_000},
    }
    failed = 0
    for name, files, expect in [(n, f, True) for n, f in bad.items()] + [(n, f, False) for n, f in good.items()]:
        with tempfile.TemporaryDirectory() as tmp:
            for rel, content in {**clean, **files}.items():
                target = Path(tmp, rel)
                target.parent.mkdir(parents=True, exist_ok=True)
                if isinstance(content, Link):
                    target.symlink_to(content)
                elif content is not None:
                    target.write_bytes(content if isinstance(content, bytes) else content.encode())
            allow = {**pinned, f"{infra}p.yaml": ("x", ())} if name.startswith("unpinned") else pinned
            findings, _ = check(Path(tmp), allow, {})
        ok = bool(findings) == expect
        failed += not ok
        print(f"{'ok  ' if ok else 'FAIL'} {'must flag' if expect else 'must pass'}: {name}", *([] if ok else findings))
    print(f"self-test: {len(bad) + len(good) - failed}/{len(bad) + len(good)} passed")
    return 1 if failed else 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    findings, count = check(Path(args.root))
    subjects(count, "allowlisted files mentioning admin elevation or the sandbox label")
    for finding in findings:
        print(f"FAIL {finding}")
    if not findings:
        print("admin elevation: mentioned only in allowlisted files, enabled only in the sandbox manifest")
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())
