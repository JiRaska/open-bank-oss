#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""Fail when a PR introduces a dependency version with no entry in verification-metadata.xml.

Why this exists: #17978 bumped aws-sdk 2.59.10 -> 2.59.11 in
`openbank-libs/gradle/libs.versions.toml` without the matching checksums. The Gradle-based
`verification-metadata (<shard>)` job never ran on it: `derive-verification-modules.py`
treated only `gradle/libs.versions.toml` (a path that does not exist) as shared, so the real
catalog selected zero modules and the job was skipped, on the PR and on the main push alike.
Every later PR rebuilding an awssdk module then went red (#18037, #18064).

This check needs no Gradle. It is a set difference over coordinates:

  effective(ref) = { (group, artifact, version) } from
      * every `*.versions.toml` catalog: libraries and plugins (as the plugin MARKER
        `<id>:<id>.gradle.plugin`) whose alias some `*.gradle.kts` actually references
        (directly or through a referenced bundle). BOM-managed entries (no version) are
        skipped — their version comes from the platform, whose own coordinate IS checked;
      * literal `"g:a:v"` coordinates in `*.gradle.kts` (implementation(...), force(...), ...);
      * with `force("g:a:v")` overriding any other version of that (g, a) — a catalog bump of a
        force-pinned library resolves to the pin, not to the catalog (bouncycastle today).

  Every coordinate in effective(HEAD) - effective(BASE) must have a
  `<component group= name= version=>` in HEAD's gradle/verification-metadata.xml.

Fail-closed: an unreadable ref, an unparseable catalog or a missing metadata file exits 2.
Usage:
    check-dependency-bump-verification.py --base <sha> [--head HEAD]
    check-dependency-bump-verification.py --self-test
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
import tomllib

METADATA = "gradle/verification-metadata.xml"
COMPONENT_RE = re.compile(r'<component group="([^"]*)" name="([^"]*)" version="([^"]*)"')
# A concrete version only: no Gradle interpolation, dynamic or range versions.
LITERAL_RE = re.compile(r'"([A-Za-z0-9_.\-]+):([A-Za-z0-9_.\-]+):([0-9][A-Za-z0-9_.\-]*)"')
FORCE_RE = re.compile(r'\bforce\(\s*"([A-Za-z0-9_.\-]+):([A-Za-z0-9_.\-]+):([0-9][A-Za-z0-9_.\-]*)"\s*\)')


class Unreadable(Exception):
    pass


def _strip_line_comments(kts: str) -> str:
    out = []
    for line in re.sub(r"/\*.*?\*/", "", kts, flags=re.S).splitlines():
        stripped = line.lstrip()
        if stripped.startswith("//"):
            continue
        # drop a trailing `// ...` that is not inside a string literal
        in_str = False
        for i, ch in enumerate(line):
            if ch == '"':
                in_str = not in_str
            elif not in_str and line.startswith("//", i):
                line = line[:i]
                break
        out.append(line)
    return "\n".join(out)


def _version(entry: dict, versions: dict, where: str) -> str | None:
    if "version.ref" in entry:
        ref = entry["version.ref"]
    else:
        v = entry.get("version")
        if v is None:
            return None  # BOM-managed
        if isinstance(v, str):
            return v
        if "ref" in v:
            ref = v["ref"]
        else:
            return v.get("strictly") or v.get("require") or v.get("prefer")
    if ref not in versions:
        raise Unreadable(f"{where}: version.ref '{ref}' is not declared in [versions]")
    return versions[ref]


def _accessor(alias: str) -> str:
    return re.sub(r"[-_]", ".", alias)


def effective(files: dict[str, str]) -> set[tuple[str, str, str]]:
    """files maps repo path -> content for every *.versions.toml and *.gradle.kts."""
    kts = "\n".join(_strip_line_comments(c) for p, c in files.items() if p.endswith(".gradle.kts"))
    used = set(re.findall(r"\blibs\.([A-Za-z0-9_.]+)", kts))

    def referenced(prefix: str, alias: str) -> bool:
        return prefix + _accessor(alias) in used

    coords: set[tuple[str, str, str]] = set()
    for path, content in files.items():
        if not path.endswith(".versions.toml"):
            continue
        try:
            cat = tomllib.loads(content)
        except tomllib.TOMLDecodeError as exc:
            raise Unreadable(f"{path}: {exc}") from exc
        versions = cat.get("versions", {})
        libs = cat.get("libraries", {})
        bundled = {a for name, members in cat.get("bundles", {}).items()
                   if referenced("bundles.", name) for a in members}
        for alias, entry in libs.items():
            if not (referenced("", alias) or alias in bundled):
                continue
            if isinstance(entry, str):
                parts = entry.split(":")
                if len(parts) == 3:
                    coords.add(tuple(parts))
                continue
            module = entry.get("module") or f"{entry.get('group')}:{entry.get('name')}"
            group, _, name = module.partition(":")
            version = _version(entry, versions, f"{path} [libraries] {alias}")
            if version:
                coords.add((group, name, version))
        for alias, entry in cat.get("plugins", {}).items():
            if not referenced("plugins.", alias):
                continue
            if isinstance(entry, str):
                pid, _, version = entry.partition(":")
            else:
                pid = entry["id"]
                version = _version(entry, versions, f"{path} [plugins] {alias}")
            if version:
                coords.add((pid, f"{pid}.gradle.plugin", version))
    coords |= set(LITERAL_RE.findall(kts))
    forced = {(g, a): v for g, a, v in FORCE_RE.findall(kts)}
    return {(g, a, forced.get((g, a), v)) for g, a, v in coords}


def check(base: dict[str, str], head: dict[str, str], metadata: str) -> tuple[list[str], int]:
    head_eff = effective(head)
    new = head_eff - effective(base)
    have = set(COMPONENT_RE.findall(metadata))
    missing = sorted(c for c in new if c not in have)
    return [f"{g}:{a}:{v}" for g, a, v in missing], len(head_eff)


def _git(*args: str) -> str:
    proc = subprocess.run(["git", *args], capture_output=True, text=True)
    if proc.returncode != 0:
        raise Unreadable(f"git {' '.join(args)}: {proc.stderr.strip()}")
    return proc.stdout


def _relevant(path: str) -> bool:
    return path.endswith(".versions.toml") or path.endswith(".gradle.kts")


def snapshot(ref: str) -> dict[str, str]:
    paths = [p for p in _git("ls-tree", "-r", "--name-only", ref).splitlines() if _relevant(p)]
    if not any(p.endswith(".versions.toml") for p in paths):
        raise Unreadable(f"{ref}: no *.versions.toml found — refusing to pass vacuously")
    # One `git cat-file --batch` instead of a `git show` per file: ~300 build scripts.
    proc = subprocess.run(["git", "cat-file", "--batch"], capture_output=True,
                          input="".join(f"{ref}:{p}\n" for p in paths).encode())
    if proc.returncode != 0:
        raise Unreadable(f"git cat-file --batch: {proc.stderr.decode().strip()}")
    out, pos, files = proc.stdout, 0, {}
    for path in paths:
        eol = out.index(b"\n", pos)
        header = out[pos:eol].split()
        if len(header) != 3 or header[1] != b"blob":
            raise Unreadable(f"{ref}:{path}: {out[pos:eol].decode()}")
        size = int(header[2])
        files[path] = out[eol + 1:eol + 1 + size].decode()
        pos = eol + 1 + size + 1
    return files


def self_test() -> None:
    cat = '[versions]\naws-sdk = "{v}"\nbc = "1.87"\nunused = "{u}"\n\n[libraries]\n' \
          'aws-sdk-s3 = {{ module = "software.amazon.awssdk:s3", version.ref = "aws-sdk" }}\n' \
          'aws-sdk-kms = {{ module = "software.amazon.awssdk:kms", version.ref = "aws-sdk" }}\n' \
          'bc-prov = {{ module = "org.bouncycastle:bcprov-jdk18on", version.ref = "bc" }}\n' \
          'bom-managed = {{ module = "io.quarkus:quarkus-rest" }}\n' \
          'never-used = {{ module = "org.x:y", version.ref = "unused" }}\n\n[plugins]\n' \
          'detekt = {{ id = "io.gitlab.arturbosch.detekt", version = "{p}" }}\n'
    build = ('dependencies {\n  implementation(libs.aws.sdk.s3)\n  implementation(libs.aws.sdk.kms)\n'
             '  implementation(libs.bc.prov)\n  implementation(libs.bom.managed)\n}\n'
             'plugins { alias(libs.plugins.detekt) }\n')
    pins = 'configurations.all { resolutionStrategy { force("org.bouncycastle:bcprov-jdk18on:1.86") } }\n'
    meta_base = "".join(f'<component group="{g}" name="{a}" version="{v}">\n' for g, a, v in [
        ("software.amazon.awssdk", "s3", "2.59.10"), ("software.amazon.awssdk", "kms", "2.59.10"),
        ("org.bouncycastle", "bcprov-jdk18on", "1.86"),
        ("io.gitlab.arturbosch.detekt", "io.gitlab.arturbosch.detekt.gradle.plugin", "1.23.8")])

    def tree(v="2.59.10", u="1", p="1.23.8", extra=""):
        return {"openbank-libs/gradle/libs.versions.toml": cat.format(v=v, u=u, p=p),
                "openbank-a/build.gradle.kts": build + extra,
                "build-logic/src/main/kotlin/pins.gradle.kts": pins}

    base = tree()
    # Known positive: #17978's exact shape — aws-sdk bumped, checksums not added.
    missing, n = check(base, tree(v="2.59.11"), meta_base)
    assert missing == ["software.amazon.awssdk:kms:2.59.11", "software.amazon.awssdk:s3:2.59.11"], missing
    assert n >= 4, n
    # Same bump WITH the checksums: clean.
    meta_ok = meta_base + ('<component group="software.amazon.awssdk" name="s3" version="2.59.11">\n'
                           '<component group="software.amazon.awssdk" name="kms" version="2.59.11">\n')
    assert check(base, tree(v="2.59.11"), meta_ok)[0] == []
    # No change: clean even though nothing about the tree is re-verified.
    assert check(base, base, meta_base)[0] == []
    # Unreferenced alias bumped: nothing resolves it, nothing to verify.
    assert check(base, tree(u="2"), meta_base)[0] == []
    # Plugin bump without its marker: flagged; with it: clean.
    assert check(base, tree(p="1.23.9"), meta_base)[0] == [
        "io.gitlab.arturbosch.detekt:io.gitlab.arturbosch.detekt.gradle.plugin:1.23.9"]
    # A force()-pinned coordinate resolves to the pin, so a catalog bump to 1.87 is not a gap ...
    head = tree()
    head["openbank-libs/gradle/libs.versions.toml"] = head[
        "openbank-libs/gradle/libs.versions.toml"].replace('bc = "1.87"', 'bc = "1.88"')
    assert check(base, head, meta_base)[0] == []
    # ... but moving the pin itself is.
    head = tree()
    head["build-logic/src/main/kotlin/pins.gradle.kts"] = pins.replace("1.86", "1.89")
    assert check(base, head, meta_base)[0] == ["org.bouncycastle:bcprov-jdk18on:1.89"]
    # A literal coordinate added to a build script: flagged; inside a comment: ignored.
    assert check(base, tree(extra='dependencies { implementation("org.z:z:3.0") }\n'),
                 meta_base)[0] == ["org.z:z:3.0"]
    assert check(base, tree(extra='// implementation("org.z:z:3.0")\n'), meta_base)[0] == []
    # Fail-closed: an unparseable catalog or an undeclared version.ref is an error, not a pass.
    for broken in ("[versions\n", '[libraries]\nx = { module = "a:b", version.ref = "nope" }\n'):
        bad = tree()
        bad["openbank-libs/gradle/libs.versions.toml"] = broken
        bad["openbank-a/build.gradle.kts"] = "implementation(libs.x)\n"
        try:
            check(base, bad, meta_base)
        except Unreadable:
            pass
        else:
            raise AssertionError(f"accepted a broken catalog: {broken!r}")
    print("check-dependency-bump-verification: self-test OK")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--base")
    ap.add_argument("--head", default="HEAD")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        self_test()
        return 0
    if not args.base:
        print("::error::--base is empty — refusing to run vacuously (PR_DIFF_BASE unset?)")
        return 2
    try:
        base, head = snapshot(args.base), snapshot(args.head)
        metadata = _git("show", f"{args.head}:{METADATA}")
        missing, subjects = check(base, head, metadata)
    except Unreadable as exc:
        print(f"::error::check-dependency-bump-verification could not run: {exc}")
        return 2
    print(f"SUBJECTS={subjects}")
    if not missing:
        print(f"OK: every dependency coordinate introduced since {args.base[:12]} has "
              f"an entry in {METADATA}.")
        return 0
    for coord in missing:
        print(f"::error file={METADATA}::{coord} is newly resolved by this PR but has no "
              f"<component> in {METADATA}")
    print(f"\n{len(missing)} coordinate(s) missing. Regenerate the checksums for the affected "
          "modules (./gradlew --write-verification-metadata sha256 <tasks>) or let "
          "dependabot-verification-metadata.yml do it on a Dependabot PR, and commit "
          f"{METADATA}.")
    return 1


if __name__ == "__main__":
    sys.exit(main())
