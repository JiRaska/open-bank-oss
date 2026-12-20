#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""Refuse known-malicious package versions, and keep new versions waiting (ADR-0409).

A hijacked release has no CVE and no severity, so dependency-review (`fail-on-severity: high`)
and the image scans have nothing to match. The OpenSSF malicious-packages feed does list it, as
an OSV record whose id starts with `MAL-`. Two checks:

1. Packages. Every (ecosystem, name, version) in a lockfile that HEAD adds over --base is looked
   up in OSV; a `MAL-` record that is not withdrawn fails the PR. `--all` looks up every locked
   package instead: a version can be reported after it was merged.
2. Cooldown. Dependabot's npm and gradle entries, whose patch updates merge without a human, must
   wait at least MIN_COOLDOWN_DAYS. GitHub does not apply a cooldown to security updates.

There is no waiver on purpose: severity and VEX do not apply to malware. A wrong record is
withdrawn upstream, and a withdrawn record no longer blocks.

Exit 0 clean, 1 finding, 2 could not look. "Could not look" covers an OSV outage, an answer that
misses the known-malicious control package, and a known lockfile format this script cannot read.

Limit: OSV also holds a few malicious releases under other ids (PYSEC-2024-154). Only `MAL-` ids
say so in a form a script can trust, so those others pass.

Only names and versions of public packages are sent to api.osv.dev. Nothing is sent when a PR
adds no package.

Usage:
    check-malicious-packages.py --base <sha>
    check-malicious-packages.py --all
    check-malicious-packages.py --self-test
"""

from __future__ import annotations

import argparse
import contextlib
import http.client
import io
import json
import re
import subprocess
import sys
import time
import urllib.request
from collections.abc import Callable, Iterable

import yaml

OSV = "https://api.osv.dev/v1"
NPM_REGISTRY = "https://registry.npmjs.org"
BATCH = 1000  # OSV's documented querybatch limit
CONTROL = ("npm", "debug", "4.4.2")  # MAL-2025-46974: the September 2025 npm hijack
DEPENDABOT = ".github/dependabot.yml"
MIN_COOLDOWN_DAYS = 7
COOLDOWN_ECOSYSTEMS = ("npm", "gradle")

Package = tuple[str, str, str]
Fetch = Callable[[str, "dict | None"], dict]

# Known lockfile formats this script cannot read. Meeting one is exit 2, never a silent skip. A
# format missing from both this list and parser_for() is not noticed: extend one of them.
UNSUPPORTED = {
    "npm-shrinkwrap.json", "pnpm-lock.yaml", "yarn.lock", "bun.lock", "bun.lockb", "uv.lock",
    "poetry.lock", "Pipfile.lock", "Cargo.lock", "Gemfile.lock", "composer.lock",
    "Package.resolved", "Podfile.lock", "gradle.lockfile", "buildscript-gradle.lockfile", "pdm.lock",
    "pylock.toml", "deno.lock", "packages.lock.json", "constraints.txt",
}


class CouldNotLook(Exception):
    """The question was not answered. Never reported as clean."""


# Both go into a URL below, so `../` or `?` in either could point it at another package.
NPM_NAME_RE = re.compile(r"(?:@[A-Za-z0-9_~-][A-Za-z0-9._~-]*/)?[A-Za-z0-9_~-][A-Za-z0-9._~-]*")
NPM_VERSION_RE = re.compile(r"\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?")


def parse_npm(text: str) -> set[Package]:
    data = json.loads(text)
    if "packages" not in data:
        raise CouldNotLook("package-lock.json has no `packages` map (lockfileVersion 1?)")
    out = set()
    for path, entry in data["packages"].items():
        # The root project and workspaces live outside node_modules; `link` points back at them.
        if "node_modules/" not in path or entry.get("link"):
            continue
        # An aliased install keeps the real package name in `name`.
        name = entry.get("name") or path.rsplit("node_modules/", 1)[1]
        version = entry.get("version")
        if not NPM_NAME_RE.fullmatch(name) or not NPM_VERSION_RE.fullmatch(version or ""):
            raise CouldNotLook(f"npm entry {path}: not a plain name and version: {name!r} {version!r}")
        # npm installs what `resolved` points at, not what `version` says. Anything but the
        # registry tarball of that name and version would be looked up as one thing and installed
        # as another. A bundled package comes inside its parent's tarball and has no source.
        source = entry.get("resolved")
        expected = f"{NPM_REGISTRY}/{name}/-/{name.rsplit('/', 1)[-1]}-{version}.tgz"
        if source != expected and not (source is None and entry.get("inBundle") is True):
            raise CouldNotLook(f"npm entry {path} resolves to {source!r}, expected {expected}")
        out.add(("npm", name, version))
    return out


# One exact `==` pin, then nothing but a marker or hashes. `===`, `==1.*` and `==1,>0` are refused:
# read as a version they would be unknown to OSV, and unknown looks the same as clean. So is a
# `+local` label. OSV itself treats other spellings (1.82.07, 1.82.7.0) as the same version.
REQUIREMENT_RE = re.compile(
    r"^([A-Za-z0-9][A-Za-z0-9._-]*)\s*(?:\[[^\]]*\])?\s*==\s*([A-Za-z0-9][A-Za-z0-9.!_-]*)"
    r"\s*(?:;[^\\]*)?(?:--hash=\S+\s*)*\\?$"
)
# pip reads several options from one line, so a hash line may hold nothing else.
HASH_LINE_RE = re.compile(r"^--hash=\S+\s*\\?$")


def parse_requirements(text: str) -> set[Package]:
    out = set()
    for raw in text.splitlines():
        line = re.sub(r"\s+#.*$", "", raw.strip())
        if not line or line.startswith("#") or HASH_LINE_RE.match(line):
            continue
        m = REQUIREMENT_RE.match(line)
        if not m:
            raise CouldNotLook(f"not a plain `name==version` pin: {line!r}")
        out.add(("PyPI", re.sub(r"[-_.]+", "-", m[1]).lower(), m[2]))
    return out


COMPONENT_RE = re.compile(r'<component group="([^"]*)" name="([^"]*)" version="([^"]*)"')


def parse_gradle(text: str) -> set[Package]:
    found = COMPONENT_RE.findall(text)
    # Gradle writes every component in one form. A reordered attribute or an XML entity would be
    # skipped or looked up under the wrong name.
    if len(found) != len(re.findall(r"<component\b", text)) or any("&" in x for c in found for x in c):
        raise CouldNotLook("a <component> is not written the way Gradle writes it")
    return {("Maven", f"{g}:{n}", v) for g, n, v in found}


def parse_go(text: str) -> set[Package]:
    out = set()
    for line in text.splitlines():
        fields = line.split()
        if not fields:
            continue
        if len(fields) != 3:
            raise CouldNotLook(f"unreadable go.sum line: {line!r}")
        out.add(("Go", fields[0], fields[1].removesuffix("/go.mod").removeprefix("v")))
    return out


def parser_for(path: str) -> Callable[[str], set[Package]] | None:
    name = path.rsplit("/", 1)[-1]
    if name in UNSUPPORTED:
        raise CouldNotLook(f"{path}: lockfile format not supported, teach {sys.argv[0]} to read it")
    if name == "package-lock.json":
        return parse_npm
    if name == "verification-metadata.xml":
        return parse_gradle
    if name == "go.sum":
        return parse_go
    if name.endswith(".txt") and ("requirements" in name or "/requirements/" in f"/{path}"):
        return parse_requirements
    return None


def locked(files: Iterable[str], read: Callable[[str], str]) -> dict[Package, str]:
    """Every locked package, with one file that locks it."""
    out: dict[Package, str] = {}
    for path in files:
        parse = parser_for(path)
        if parse is None:
            continue
        try:
            packages = parse(read(path))
        except (CouldNotLook, ValueError, AttributeError) as e:
            raise CouldNotLook(f"{path}: {e}") from e
        if not packages:
            raise CouldNotLook(f"{path}: parsed to zero packages")
        for p in packages:
            out.setdefault(p, path)
    return out


def git(*args: str) -> str:
    r = subprocess.run(["git", *args], capture_output=True, text=True, check=False)
    if r.returncode != 0:
        raise CouldNotLook(f"git {' '.join(args)}: {r.stderr.strip()}")
    return r.stdout


def locked_at(ref: str) -> dict[Package, str]:
    files = git("ls-tree", "-r", "--name-only", "-z", ref).split("\0")
    return locked(filter(None, files), lambda p: git("show", f"{ref}:{p}"))


def fetch(url: str, body: dict | None) -> dict:
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"})
    error: Exception | None = None
    for delay in (0, 2, 5):  # under a minute in the worst case, inside the gate's time budget
        time.sleep(delay)
        try:
            with urllib.request.urlopen(req, timeout=15) as r:
                return json.load(r)
        except (OSError, http.client.HTTPException, ValueError) as e:
            error = e
    raise CouldNotLook(f"{url}: {error}")


def malicious(packages: Iterable[Package], get: Fetch) -> dict[Package, list[str]]:
    """The packages with a live MAL- record. Raises unless the control package is among them."""
    todo: list[tuple[Package, str | None]] = [(p, None) for p in sorted({*packages, CONTROL})]
    ids: dict[Package, set[str]] = {}
    while todo:
        chunk, todo = todo[:BATCH], todo[BATCH:]
        queries = [
            {"package": {"ecosystem": e, "name": n}, "version": v}
            | ({"page_token": token} if token else {})
            for (e, n, v), token in chunk
        ]
        results = get(f"{OSV}/querybatch", {"queries": queries}).get("results")
        if not isinstance(results, list) or len(results) != len(chunk):
            raise CouldNotLook("OSV did not answer every query in the batch")
        for (package, _), result in zip(chunk, results, strict=True):
            for vuln in (result or {}).get("vulns", []):
                if vuln["id"].startswith("MAL-"):
                    ids.setdefault(package, set()).add(vuln["id"])
            if (result or {}).get("next_page_token"):
                todo.append((package, result["next_page_token"]))
    if CONTROL not in ids:
        raise CouldNotLook(
            f"OSV no longer reports the control package {CONTROL[1]}@{CONTROL[2]} as malicious, "
            "so its silence about the others proves nothing"
        )
    live: dict[Package, list[str]] = {}
    for package, found in ids.items():
        keep = [i for i in sorted(found) if not get(f"{OSV}/vulns/{i}", None).get("withdrawn")]
        if keep:
            live[package] = keep
    return live


def cooldown_findings(text: str) -> list[str]:
    out, seen = [], set()
    for entry in (yaml.safe_load(text) or {}).get("updates", []):
        ecosystem = entry.get("package-ecosystem")
        if ecosystem not in COOLDOWN_ECOSYSTEMS:
            continue
        seen.add(ecosystem)
        where = f"{ecosystem} {entry.get('directory') or entry.get('directories')}"
        cooldown = entry.get("cooldown") or {}
        days = {k: v for k, v in cooldown.items() if k.endswith("-days")}
        if "default-days" not in days:
            out.append(f"{where}: no cooldown default-days")
        out += [f"{where}: {k} is {v}, minimum {MIN_COOLDOWN_DAYS}"
                for k, v in days.items() if not isinstance(v, int) or v < MIN_COOLDOWN_DAYS]
        if cooldown.get("exclude") or cooldown.get("include"):
            out.append(f"{where}: cooldown include/exclude lets packages skip the wait")
    out += [f"no {e} entry found" for e in COOLDOWN_ECOSYSTEMS if e not in seen]
    return out


def added(head: Iterable[Package], base: Callable[[], Iterable[Package]]) -> set[Package]:
    """What HEAD adds. An unreadable base means everything, so that a PR can repair the base."""
    try:
        return set(head) - set(base())
    except CouldNotLook as e:
        print(f"base not readable, looking up every package: {e}")
        return set(head)


def run(base: str | None) -> int:
    head = locked_at("HEAD")
    wanted = set(head) if base is None else added(head, lambda: locked_at(base))
    findings = [f"{DEPENDABOT}: {f}" for f in cooldown_findings(git("show", f"HEAD:{DEPENDABOT}"))]
    if wanted:
        hits = malicious(wanted, fetch)
        findings += [f"{head[p]}: {p[0]} {p[1]}@{p[2]} is known malicious: {', '.join(i)}"
                     for p, i in sorted(hits.items()) if p in wanted]
    print(f"SUBJECTS={len(head)}")
    print(f"{len(head)} locked packages, {len(wanted)} looked up in OSV, {len(findings)} finding(s)")
    for f in findings:
        print(f"::error title=Dependency intake (ADR-0409)::{f}")
    if findings:
        print("Malicious package: remove it or pin an earlier version, and treat any machine that "
              "installed it as compromised. There is no waiver.")
    return 1 if findings else 0


def self_test() -> int:
    failed: list[str] = []

    def expect(name: str, ok: bool) -> None:
        if not ok:
            failed.append(name)

    def refuses(name: str, call: Callable[[], object]) -> None:
        try:
            call()
        except CouldNotLook:
            return
        failed.append(name)

    def osv(records: dict[Package, list[str]], withdrawn: set[str] = frozenset(), page: bool = False):
        def get(url: str, body: dict | None) -> dict:
            if body is None:
                i = url.rsplit("/", 1)[1]
                return {"id": i, **({"withdrawn": "2026-01-01T00:00:00Z"} if i in withdrawn else {})}
            results = []
            for q in body["queries"]:
                p = (q["package"]["ecosystem"], q["package"]["name"], q["version"])
                if page and "page_token" not in q:
                    results.append({"next_page_token": "t"})
                else:
                    results.append({"vulns": [{"id": i} for i in records[p]]} if p in records else {})
            return {"results": results}
        return get

    control = {CONTROL: ["MAL-2025-46974"]}
    bad, good = ("npm", "chalk", "5.6.1"), ("npm", "chalk", "5.6.0")
    everything = control | {bad: ["GHSA-x", "MAL-1"], good: ["GHSA-y"]}
    expect("a malicious version must be found", malicious([bad, good], osv(everything)).get(bad) == ["MAL-1"])
    expect("an ordinary vulnerability is not malware", good not in malicious([bad, good], osv(everything)))
    expect("a record on a later page must be found", bad in malicious([bad], osv(everything, page=True)))
    expect("a withdrawn record must not block", bad not in malicious([bad], osv(everything, {"MAL-1"})))
    many = [("npm", f"p{i}", "1.0.0") for i in range(BATCH + 5)]
    expect("a hit in the second batch must be found",
           many[-1] in malicious(many, osv(control | {many[-1]: ["MAL-2"]})))
    refuses("an OSV that lost the control package must not read clean", lambda: malicious([good], osv({})))
    refuses("a short OSV answer must not read clean", lambda: malicious([good], lambda u, b: {"results": []}))

    def npm(path: str, **entry: object) -> set[Package]:
        return parse_npm(json.dumps({"packages": {"": {"name": "root", "version": "1.0.0"}, path: entry}}))

    reg = NPM_REGISTRY
    expect("npm: nested and scoped name", npm(
        "node_modules/a/node_modules/@s/b", version="2.0.0", resolved=f"{reg}/@s/b/-/b-2.0.0.tgz",
    ) == {("npm", "@s/b", "2.0.0")})
    expect("npm: aliased name", npm(
        "node_modules/alias", name="real", version="3.0.0", resolved=f"{reg}/real/-/real-3.0.0.tgz",
    ) == {("npm", "real", "3.0.0")})
    expect("npm: a workspace link is not a package", npm("node_modules/ws", link=True) == set())
    expect("npm: a bundled package is still looked up",
           npm("node_modules/a/node_modules/b", version="1.0.0", inBundle=True) == {("npm", "b", "1.0.0")})
    for why, source in {
        "another version": f"{reg}/b/-/b-1.0.1.tgz",
        "another package": f"{reg}/c/-/c-1.0.0.tgz",
        "another host": "https://registry.npmjs.org.evil.example/b/-/b-1.0.0.tgz",
        "a git source": "git+ssh://git@github.com/o/b.git#abc",
        "no source": None,
    }.items():
        refuses(f"npm: must refuse a package that resolves to {why}",
                lambda source=source: npm("node_modules/b", version="1.0.0", resolved=source))
    for name, version in (("b/../debug/-/debug-4.4.2.tgz?", "1.0.0"), ("..", "1.0.0"), ("a/b", "1.0.0"),
                          ("b", "1.0.0/../x"), ("b", "1.0.0?x"), ("b", "")):
        refuses(f"npm: must refuse the crafted entry {name!r} {version!r}", lambda n=name, v=version: npm(
            "node_modules/b", name=n, version=v, resolved=f"{reg}/{n}/-/{n.rsplit('/', 1)[-1]}-{v}.tgz"))
    refuses("npm: inBundle must not excuse a foreign source", lambda: npm(
        "node_modules/b", version="1.0.0", inBundle=True, resolved="https://evil.example/b-1.0.0.tgz"))
    expect("pip: extras, markers and hashes",
           parse_requirements('Font_Tools[woff]==4.1 ; python_version > "3" \\\n    --hash=sha256:aa\n# c\n')
           == {("PyPI", "font-tools", "4.1")})
    expect("gradle components", parse_gradle('<component group="g" name="n" version="1">') == {("Maven", "g:n", "1")})
    refuses("gradle: reordered attributes must not be skipped",
            lambda: parse_gradle('<component name="n" group="g" version="1">'))
    refuses("gradle: an entity must not be read literally",
            lambda: parse_gradle('<component group="g" name="n" version="1&#46;0">'))
    expect("only added packages are looked up", added([bad, good], lambda: [good]) == {bad})
    with contextlib.redirect_stdout(io.StringIO()):
        everything_again = added([bad], lambda: parse_go("x\n"))
    expect("an unreadable base means every package", everything_again == {bad})

    def answer(error: Exception) -> int:
        def broken() -> int:
            raise error
        with contextlib.redirect_stdout(io.StringIO()):  # no error annotations on a green run
            return guarded(broken)

    for error in (CouldNotLook("x"), http.client.IncompleteRead(b""), KeyError("id")):
        expect(f"{type(error).__name__} is exit 2, never a finding", answer(error) == 2)
    expect("go.sum", parse_go("m v1.2.0 h1:x\nm v1.2.0/go.mod h1:y\n") == {("Go", "m", "1.2.0")})
    for line in ("a>=1", "a===1.0", "a==1.*", "a==1.0,>0", "a", "a @ https://e.org/a.whl",
                 "--requirement other.txt", "-r other.txt", "a==1.0+x",
                 "--hash=sha256:aa -r other.txt", "--no-binary a -r other.txt"):
        refuses(f"must not be skipped or misread: {line}", lambda line=line: parse_requirements(line))
    refuses("an unknown lockfile format must not be skipped", lambda: locked(["x/pnpm-lock.yaml"], lambda p: ""))
    refuses("a Gradle lockfile must not be skipped", lambda: locked(["x/gradle.lockfile"], lambda p: ""))
    refuses("a lockfile that parses to nothing must not pass", lambda: locked(["go.sum"], lambda p: ""))
    refuses("a broken lockfile must not pass", lambda: locked(["package-lock.json"], lambda p: "{"))

    def dependabot(npm_cooldown: str) -> list[str]:
        return cooldown_findings(
            "updates:\n"
            "  - {package-ecosystem: gradle, directory: /, cooldown: {default-days: 7}}\n"
            f"  - {{package-ecosystem: npm, directory: /ui{npm_cooldown}}}\n"
            "  - {package-ecosystem: docker, directory: /}\n")

    expect("a 7 day cooldown passes, docker is not covered", not dependabot(", cooldown: {default-days: 7}"))
    expect("a missing cooldown fails", bool(dependabot("")))
    expect("a short cooldown fails", bool(dependabot(", cooldown: {default-days: 2}")))
    expect("a short patch cooldown fails",
           bool(dependabot(", cooldown: {default-days: 7, semver-patch-days: 1}")))
    expect("an excluded package fails", bool(dependabot(", cooldown: {default-days: 7, exclude: ['*']}")))
    expect("a missing ecosystem fails", bool(cooldown_findings("updates: []\n")))

    for name in failed:
        print(f"SELF-TEST FAIL: {name}")
    print("self-test FAILED" if failed else "self-test OK")
    return 1 if failed else 0


def guarded(call: Callable[[], int]) -> int:
    """Python exits 1 on an uncaught exception, and 1 means a finding here."""
    try:
        return call()
    except Exception as e:  # noqa: BLE001 - any surprise is "could not look"
        print(f"::error title=Dependency intake (ADR-0409)::could not look, so nothing is proven: "
              f"{type(e).__name__}: {e}")
        return 2


def main() -> int:
    ap = argparse.ArgumentParser()
    mode = ap.add_mutually_exclusive_group(required=True)
    mode.add_argument("--base")
    mode.add_argument("--all", action="store_true")
    mode.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    return guarded(lambda: run(None if args.all else args.base))


if __name__ == "__main__":
    sys.exit(main())
