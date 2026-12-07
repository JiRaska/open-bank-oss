#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Governed pack hashes stay stable: goldens are declared, present and append-only (ADR-0394 D7).

Families and their goldens are declared in openbank-libs/governance/pack-hash-families.yaml. This
checker never computes any family's hash — each module's own test suite asserts input -> hash
against the Kotlin implementation. What it holds is the thing a refactor would quietly "fix" when
that test goes red: the committed golden.

  (a) inventory  every declared golden file and test class exists; a family not in the
                 `missing_golden` baseline has at least one golden and a test class; a baseline
                 entry whose family now declares goldens is STALE; a family that was not baselined
                 at the base may not enter the baseline (ratchet).
  (b) append-only against --base (the PR merge-base): a `file` golden present at the base may not be
                 modified or deleted; every 64-hex literal of an `inline` golden at the base must
                 still be present. A deliberate algorithm change adds a NEW hashProfile/version with
                 NEW goldens instead of rewriting the old ones.
  (c) discovery  any tracked *.sha256 / *.canonical.json under a src/test tree that no family
                 declares (and `not_a_pack_golden` does not explain) is reported, so new goldens get
                 registered and thereby protected.

Without --base (push to main, local run) (b) and the ratchet half of (a) are skipped and say so.
Advisory: findings print ::warning and exit 0 unless --enforce. Prints SUBJECTS=<declared families>.
"""
from __future__ import annotations

import argparse
import pathlib
import re
import subprocess
import sys
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import gatelib  # noqa: E402

DECL = "openbank-libs/governance/pack-hash-families.yaml"
HEX64 = re.compile(r"(?<![0-9a-f])[0-9a-f]{64}(?![0-9a-f])")
GOLDEN_SUFFIXES = (".sha256", ".canonical.json")
ALGO_HINT = ("a deliberate hash-algorithm change must add a NEW hashProfile/version with NEW goldens "
             "and keep the old ones; pinned and signed hashes on live contracts depend on them")


class BaseUnreadable(Exception):
    pass


def git(root: pathlib.Path, *args: str) -> subprocess.CompletedProcess:
    # Hermetic: an inherited GIT_DIR / GIT_INDEX_FILE (run-gates, a hook, a worktree) would make
    # `-C <fixture>` read the OUTER repository — measured: the self-test's fixture listed the real
    # tree's goldens under run-gates.py until this was added.
    return subprocess.run(["git", "-C", str(root), *args], capture_output=True, text=True,
                          env=gatelib.hermetic_git_env())


def base_blob(root: pathlib.Path, base: str, path: str) -> str | None:
    """Content of `path` at `base`, None when the base genuinely lacks it. Any git failure raises."""
    ls = git(root, "ls-tree", base, "--", path)
    if ls.returncode:
        raise BaseUnreadable(f"git ls-tree {base} failed: {ls.stderr.strip()}")
    if not ls.stdout.strip():
        return None
    r = git(root, "show", f"{base}:{path}")
    if r.returncode:
        raise BaseUnreadable(f"git show {base}:{path} failed: {r.stderr.strip()}")
    return r.stdout


def tracked_candidates(root: pathlib.Path) -> list[str]:
    r = git(root, "ls-files")
    if r.returncode:
        raise BaseUnreadable(f"git ls-files failed: {r.stderr.strip()}")
    return sorted(p for p in r.stdout.splitlines()
                  if "/src/test/" in f"/{p}" and p.endswith(GOLDEN_SUFFIXES))


def run(root: pathlib.Path, base: str) -> list[str]:
    findings: list[str] = []
    decl_path = root / DECL
    if not decl_path.is_file():
        gatelib.subjects(0, "declared families")
        return [f"{DECL} not found"]
    decl = gatelib.loads(decl_path.read_text(encoding="utf-8")) or {}
    families = decl.get("families") or []
    baseline = decl.get("missing_golden") or {}
    explained = decl.get("not_a_pack_golden") or {}
    gatelib.subjects(len(families), "declared families")

    ids = [f.get("id") for f in families]
    for dup in sorted({i for i in ids if ids.count(i) > 1}):
        findings.append(f"family {dup!r} declared more than once")
    declared_paths: set[str] = set()

    # (a) inventory
    for fam in families:
        fid = fam.get("id")
        goldens = fam.get("goldens") or []
        test = fam.get("test_class")
        if not (root / str(fam.get("module", ""))).is_dir():
            findings.append(f"{fid}: module {fam.get('module')!r} does not exist")
        for g in goldens:
            p = g.get("path", "")
            declared_paths.add(p)
            if g.get("kind") not in ("file", "inline"):
                findings.append(f"{fid}: golden {p} has kind {g.get('kind')!r} (expected file|inline)")
            if not (root / p).is_file():
                findings.append(f"{fid}: golden {p} is declared but missing on disk")
            elif g.get("kind") == "inline" and not HEX64.search((root / p).read_text(encoding="utf-8")):
                findings.append(f"{fid}: inline golden {p} contains no 64-hex literal")
        if test and not (root / test).is_file():
            findings.append(f"{fid}: test class {test} is declared but missing on disk")
        if fid in baseline:
            if goldens:
                findings.append(f"{fid}: STALE missing_golden entry — the family now declares goldens; "
                                f"delete the baseline entry")
        elif not goldens or not test:
            findings.append(f"{fid}: no golden and/or test_class, and not in the missing_golden baseline")
    for b in sorted(set(baseline) - set(ids)):
        findings.append(f"missing_golden entry {b!r} names no declared family")

    # (c) discovery
    for p in tracked_candidates(root):
        if p not in declared_paths and p not in explained:
            findings.append(f"undeclared golden {p}: register it under a family in {DECL} "
                            f"(or explain it under not_a_pack_golden)")

    # (b) append-only + baseline ratchet
    if not base:
        print("::notice::no --base: append-only and baseline-ratchet checks skipped (inventory and discovery ran)")
        return findings
    if git(root, "rev-parse", "--verify", "--quiet", f"{base}^{{commit}}").returncode:
        raise BaseUnreadable(f"base {base!r} is not a commit in this clone")
    base_decl_text = base_blob(root, base, DECL)
    base_decl = gatelib.loads(base_decl_text) if base_decl_text else {}
    base_decl = base_decl or {}
    base_ids = {f.get("id") for f in base_decl.get("families") or []}
    base_baseline = set(base_decl.get("missing_golden") or {})
    for fid in sorted(set(baseline) - base_baseline):
        if fid in base_ids:
            findings.append(f"{fid}: re-entered the missing_golden baseline — the ratchet only shrinks")
    base_goldens = [(f.get("id"), g) for f in base_decl.get("families") or [] for g in f.get("goldens") or []]
    for fid, g in base_goldens:
        p, kind = g.get("path", ""), g.get("kind")
        old = base_blob(root, base, p)
        if old is None:
            continue
        cur = root / p
        if not cur.is_file():
            findings.append(f"{fid}: golden {p} was DELETED — {ALGO_HINT}")
            continue
        new = cur.read_text(encoding="utf-8")
        if kind == "file" and new != old:
            findings.append(f"{fid}: golden {p} was MODIFIED — {ALGO_HINT}")
        elif kind == "inline":
            for lit in sorted(set(HEX64.findall(old)) - set(HEX64.findall(new))):
                findings.append(f"{fid}: pinned hash {lit[:12]}… removed from {p} — {ALGO_HINT}")
    return findings


# ---------------------------------------------------------------------------------------- self-test

FAMILY_YAML = """families:
  - id: pack-a
    module: mod
    hash_class: x.A
    test_class: mod/src/test/ATest.kt
    goldens:
      - {kind: file, path: mod/src/test/resources/a.sha256}
      - {kind: inline, path: mod/src/test/ATest.kt}
  - id: pack-b
    module: mod
    hash_class: x.B
    test_class: null
    goldens: []
missing_golden:
  pack-b: "no golden yet"
not_a_pack_golden: {}
"""
H1, H2 = "a" * 64, "b" * 64


def _fixture(tmp: pathlib.Path) -> tuple[pathlib.Path, str]:
    root = tmp / "repo"
    env = gatelib.hermetic_git_env()
    (root / "mod/src/test/resources").mkdir(parents=True)
    (root / "openbank-libs/governance").mkdir(parents=True)
    (root / DECL).write_text(FAMILY_YAML)
    (root / "mod/src/test/resources/a.sha256").write_text(H1 + "\n")
    (root / "mod/src/test/ATest.kt").write_text(f'const val X = "{H2}"\n')
    subprocess.run(["git", "init", "-q", str(root)], check=True, env=env)
    subprocess.run(["git", "-C", str(root), "add", "-A"], check=True, env=env)
    subprocess.run(["git", "-C", str(root), "commit", "-q", "-m", "base"], check=True, env=env)
    base = subprocess.run(["git", "-C", str(root), "rev-parse", "HEAD"], check=True, env=env,
                          capture_output=True, text=True).stdout.strip()
    return root, base


def _track(root: pathlib.Path, path: str) -> None:
    subprocess.run(["git", "-C", str(root), "add", path], check=True, env=gatelib.hermetic_git_env())


def self_test() -> int:
    failures = 0

    def case(name: str, mutate, expect: str | None, use_base: bool = True) -> None:
        nonlocal failures
        with tempfile.TemporaryDirectory() as t:
            root, base = _fixture(pathlib.Path(t))
            mutate(root)
            try:
                found = run(root, base if use_base else "")
            except BaseUnreadable as e:
                found = [f"UNREADABLE {e}"]
            ok = (not found) if expect is None else any(expect in f for f in found)
            print(f"  {'ok  ' if ok else 'FAIL'} {name}" + ("" if ok else f" -> {found}"))
            failures += 0 if ok else 1

    decl = lambda r: r / DECL  # noqa: E731
    case("known-good tree is clean", lambda r: None, None)
    case("modified file golden fails", lambda r: (r / "mod/src/test/resources/a.sha256").write_text(H2 + "\n"), "MODIFIED")
    case("deleted file golden fails", lambda r: (r / "mod/src/test/resources/a.sha256").unlink(), "DELETED")
    case("changed inline literal fails",
         lambda r: (r / "mod/src/test/ATest.kt").write_text(f'const val X = "{"c" * 64}"\n'), "removed from")
    case("inline file may change around its literal",
         lambda r: (r / "mod/src/test/ATest.kt").write_text(f'// note\nconst val X = "{H2}"\nconst val Y = 1\n'), None)

    def add_new(r):
        (r / "mod/src/test/resources/new.sha256").write_text(H2)
        decl(r).write_text(decl(r).read_text().replace(
            "      - {kind: inline, path: mod/src/test/ATest.kt}",
            "      - {kind: inline, path: mod/src/test/ATest.kt}\n      - {kind: file, path: mod/src/test/resources/new.sha256}"))
        _track(r, "mod/src/test/resources/new.sha256")
    case("new declared golden passes", add_new, None)

    def undeclared(r):
        (r / "mod/src/test/resources/stray.sha256").write_text(H2)
        _track(r, "mod/src/test/resources/stray.sha256")
    case("undeclared golden is a finding", undeclared, "undeclared golden")

    def stale(r):
        decl(r).write_text(decl(r).read_text().replace(
            "    goldens: []", "    goldens:\n      - {kind: inline, path: mod/src/test/ATest.kt}"))
    case("stale baseline entry is a finding", stale, "STALE")

    def reenter(r):
        t = decl(r).read_text().replace('  pack-b: "no golden yet"', '  pack-b: "no golden yet"\n  pack-a: "back"')
        decl(r).write_text(t)
    case("family re-entering the baseline is a finding", reenter, "re-entered")
    case("declared golden missing on disk is a finding (no base)",
         lambda r: (r / "mod/src/test/resources/a.sha256").unlink(), "missing on disk", use_base=False)
    case("unbaselined family without golden is a finding",
         lambda r: decl(r).write_text(decl(r).read_text().replace('  pack-b: "no golden yet"\n', "")), "not in the missing_golden")

    def bad_base(r):
        pass
    with tempfile.TemporaryDirectory() as t:
        root, _ = _fixture(pathlib.Path(t))
        try:
            run(root, "0" * 40)
            print("  FAIL unreadable base raises"); failures += 1
        except BaseUnreadable:
            print("  ok   unreadable base raises (never read as 'no goldens at base')")

    print(f"self-test: {'PASS' if not failures else f'{failures} FAILED'}")
    return 1 if failures else 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".")
    ap.add_argument("--base", default="")
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    try:
        findings = run(pathlib.Path(a.root).resolve(), a.base.strip())
    except BaseUnreadable as e:
        print(f"::error::pack-hash-stability could not read the base: {e}")
        return 1
    level = "error" if a.enforce else "warning"
    for f in findings:
        print(f"::{level}::pack-hash-stability: {f}")
    print(f"pack-hash-stability: {len(findings)} finding(s)" + ("" if a.enforce else " (ADVISORY)"))
    return 1 if (findings and a.enforce) else 0


if __name__ == "__main__":
    sys.exit(main())
