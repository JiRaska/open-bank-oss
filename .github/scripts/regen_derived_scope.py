#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Hold the three descriptions of "what makes a derived file stale" to each other.

  1. what the generators READ                     (fact, measured here)
  2. the sources GENERATORS in regen-derived.sh DECLARES  (used by regen-derived.sh and the merge train)
  3. the push `paths:` of derived-artefact-autoheal.yml   (decides whether main is repaired)

Before this, only the list of generator PROGRAMS was checked, so (3) was a hand-kept copy of (2) that
had fallen behind it: a merge that changed only `openbank-infra/aws/**` left crypto-inventory.json
stale on main and started no repair. (2) had in turn fallen behind (1).

  --check-paths  (3) must be exactly what (2) derives to. Prints the block to paste when it is not.
  --trace        every tracked file a generator opens must be declared in (2). Runs the generators over
                 a throwaway copy of the tree, never over the checkout.
  --self-test    both checks reject what they exist to reject.

Limits of --trace, so its green is not over-read: it sees files OPENED by Python generators, not
directory listings, and not what the shell generators read (gen-index.sh, the bundle scripts); those
are printed as "not traced". A generator that decides to open a file only on some input is seen only
when today's tree has that input.
"""
from __future__ import annotations

import fnmatch
import os
import pathlib
import queue
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor
from unittest import mock

import yaml

# Explicit, because PYTHONSAFEPATH=1 keeps this directory off sys.path.
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from gatelib import hermetic_git_env  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[2]
REGEN_REL = ".github/scripts/regen-derived.sh"
WORKFLOW_REL = ".github/workflows/derived-artefact-autoheal.yml"
BUNDLES = "__BUNDLES__"
# Generators --trace cannot run here, with the reason. An entry naming no generator is an error.
NOT_TRACED = {
    "github-api-cidrs": "its source is a live GitHub endpoint, not a file; a gate must not depend on it",
    "adr-index": "shell generator: the Python audit hook cannot see its reads",
    "bundles": "shell generators: the Python audit hook cannot see their reads",
}
# Extra arguments for the trace. --no-opa skips a proof that needs the opa binary and writes nothing.
TRACE_ARGS = {"agents-opa-data": ["--no-opa"]}

# These read all their sources, then prove the result with the opa binary. Where opa is not installed
# (the CI gates job) that proof exits with this message, and the reads made before it are still
# checked. Any other failure of the same generator fails the trace.
NEEDS_OPA = {"case-collaboration-opa-data": "ValueError: opa is required for the differential decision proof"}
TREES = 2   # copies of the tree, and so generators traced at once

AUDIT_HOOK = '''\
import os, sys
_log, _root = os.environ.get("REGEN_TRACE_LOG"), os.environ.get("REGEN_TRACE_ROOT")
if _log and _root:
    _fd = os.open(_log, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600)
    def _hook(event, args):
        if event != "open" or not isinstance(args[0], (str, bytes, os.PathLike)):
            return
        path = os.path.abspath(os.fsdecode(args[0]))
        if path.startswith(_root + os.sep):
            mode, flags = args[1], args[2] if isinstance(args[2], int) else 0
            write = (isinstance(mode, str) and any(c in mode for c in "wax+")) \\
                or bool(flags & (os.O_WRONLY | os.O_RDWR))
            os.write(_fd, (("W" if write else "R") + path[len(_root) + 1:] + "\\0").encode())
    sys.addaudithook(_hook)
'''


class ScopeError(Exception):
    pass


# ── the declared inventory ───────────────────────────────────────────────────────────────────────
def _array(text: str, name: str) -> list[str]:
    m = re.search(rf"^{name}=\((.*?)^\)", text, re.M | re.S)
    if not m:
        raise ScopeError(f"{REGEN_REL} has no {name}=( ... ) array")
    return re.findall(r'^\s*"([^"]+)"', m.group(1), re.M)


def inventory(text: str) -> list[tuple[str, str, list[str]]]:
    """(name, command, declared source fragments) per GENERATORS entry."""
    out = []
    for entry in _array(text, "GENERATORS"):
        parts = entry.split("|")
        if len(parts) != 3 or not parts[2].split():
            raise ScopeError(f"malformed GENERATORS entry, want name|command|sources: {entry!r}")
        out.append((parts[0], parts[1], parts[2].split()))
    if not out:
        raise ScopeError("GENERATORS is empty")
    return out


def programs(command: str) -> list[str]:
    return [t for t in shlex.split(command) if "/" in t and t.endswith((".py", ".sh"))]


# ── (3) == (2) ───────────────────────────────────────────────────────────────────────────────────
def derived_paths(text: str) -> list[str]:
    """The `paths:` filter the inventory implies. A fragment matches anywhere in a path (the
    matches_any() rule), which GitHub's filter syntax spells `**<fragment>**`."""
    fragments, code = set(), {REGEN_REL, WORKFLOW_REL}
    for _name, command, sources in inventory(text):
        fragments.update(sources)
        code.update(programs(command))
    m = re.search(r"-name '(gen-[^']*)'", text)
    if not m:
        raise ScopeError("cannot find the bundle scripts' `find -name` pattern")
    minimal = {f for f in fragments if not any(o != f and o in f for o in fragments)}
    code = {c for c in code if not any(f in c for f in minimal)}
    return sorted(f"**{f}**" for f in minimal) + sorted(code | {f"**/{m.group(1)}"})


def workflow_paths(workflow: str) -> list[str]:
    doc = yaml.safe_load(workflow)
    push = (doc.get("on", doc.get(True)) or {}).get("push") or {}
    return list(push.get("paths") or [])


def check_paths(regen: str, workflow: str) -> list[str]:
    want, have = derived_paths(regen), workflow_paths(workflow)
    errs = [f"source not covered by the autoheal push paths: {p}" for p in want if p not in have]
    errs += [f"autoheal push path that no generator declares: {p}" for p in have if p not in want]
    if errs:
        errs.append(f"the `paths:` list in {WORKFLOW_REL} must be exactly:\n"
                    + "\n".join(f'      - "{p}"' for p in want))
    return errs


# ── (2) covers (1) ───────────────────────────────────────────────────────────────────────────────
def undeclared(reads: set[str], writes: set[str], sources: list[str], command: str,
               outputs: list[str]) -> list[str]:
    """Reads that nothing declares. A generator's own program and outputs are not sources, and neither
    is another generator's output: that one's sources are declared on its own entry."""
    own = set(programs(command)) | writes
    return sorted(p for p in reads - own
                  if not any(s in p for s in sources)
                  and not any(fnmatch.fnmatchcase(p, o) and p.count("/") == o.count("/") for o in outputs))


def copy_tree(root: pathlib.Path, dst: pathlib.Path) -> set[str]:
    """Tracked files as they are on disk, plus the index, so `git ls-files` answers in the copy."""
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}

    def git(*a: str, cwd: pathlib.Path = root) -> bytes:
        return subprocess.run(["git", "-C", str(cwd), *a], check=True, capture_output=True, env=env).stdout

    tracked = {p for p in git("ls-files", "-z").decode().split("\0") if p and (root / p).is_file()}
    for d in {os.path.dirname(p) for p in tracked}:
        (dst / d).mkdir(parents=True, exist_ok=True)
    with ThreadPoolExecutor(8) as pool:
        list(pool.map(lambda p: shutil.copy(root / p, dst / p), tracked))
    git("init", "-q", cwd=dst)
    index = git("rev-parse", "--path-format=absolute", "--git-path", "index").decode().strip()
    shutil.copyfile(index, dst / ".git" / "index")
    return tracked


def stopped_at_opa(name: str, stderr: str) -> bool:
    return (shutil.which("opa") is None and name in NEEDS_OPA
            and stderr.strip().splitlines()[-1:] == [NEEDS_OPA[name]])


def trace_one(tree: pathlib.Path, hook: pathlib.Path, name: str, command: str) -> tuple[set[str], set[str]]:
    log = hook / f"{name}.log"
    argv = shlex.split(command) + TRACE_ARGS.get(name, [])
    argv[0] = sys.executable if argv[0] == "python3" else argv[0]
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    env.update(PYTHONPATH=str(hook), PYTHONDONTWRITEBYTECODE="1", REGEN_TRACE_LOG=str(log),
               REGEN_TRACE_ROOT=str(tree))
    p = subprocess.run(argv, cwd=tree, env=env, capture_output=True, text=True, timeout=240)
    if p.returncode and not stopped_at_opa(name, p.stderr):
        raise ScopeError(f"{name} exited {p.returncode} in the trace: {(p.stderr or p.stdout).strip()[-400:]}")
    events = log.read_bytes().decode().split("\0") if log.exists() else []
    return {e[1:] for e in events if e[:1] == "R"}, {e[1:] for e in events if e[:1] == "W"}


def check_trace(root: pathlib.Path) -> tuple[list[str], int, list[str]]:
    """(errors, generators traced, report lines)"""
    text = (root / REGEN_REL).read_text(encoding="utf-8")
    inv, outputs = inventory(text), _array(text, "DERIVED_OUTPUTS")
    names = {n for n, _c, _s in inv}
    errs = [f"stale NOT_TRACED entry, no such generator: {n}" for n in sorted(set(NOT_TRACED) - names)]
    lines = [f"not traced: {n} ({NOT_TRACED[n]})" for n in sorted(names & set(NOT_TRACED))]
    todo = [e for e in inv if e[0] not in NOT_TRACED]
    with tempfile.TemporaryDirectory() as t:
        base = pathlib.Path(t).resolve()
        hook = base / "hook"
        hook.mkdir()
        # One generator at a time per tree: they rewrite files in place, and some read what others
        # write, so two in one tree could meet a half-written file and fail for no reason of the PR's.
        trees: queue.Queue[pathlib.Path] = queue.Queue()
        for i in range(TREES):
            (base / f"tree{i}").mkdir()
            tracked = copy_tree(root, base / f"tree{i}")
            trees.put(base / f"tree{i}")
        (hook / "sitecustomize.py").write_text(AUDIT_HOOK, encoding="utf-8")

        def one(entry):
            tree = trees.get()
            try:
                return trace_one(tree, hook, entry[0], entry[1])
            except (ScopeError, subprocess.TimeoutExpired) as e:
                return e
            finally:
                trees.put(tree)

        with ThreadPoolExecutor(TREES) as pool:
            results = list(pool.map(one, todo))
    for (name, command, sources), result in zip(todo, results, strict=True):
        if isinstance(result, Exception):
            errs.append(str(result))
            continue
        reads, writes = result[0] & tracked, result[1]
        # A generator always opens at least its own program; none means the hook recorded nothing.
        if not reads - writes:
            errs.append(f"{name}: the trace recorded no read at all, so it proves nothing")
        missing = undeclared(reads, writes, sources, command, outputs)
        lines.append(f"{name}: {len(reads)} tracked file(s) read, {len(missing)} undeclared"
                     + (" (no opa: traced up to its opa proof)" if name in NEEDS_OPA and shutil.which("opa") is None else ""))
        if missing:
            errs.append(f"{name} reads {len(missing)} file(s) its GENERATORS entry does not declare, e.g. "
                        + ", ".join(missing[:5]))
    return errs, len(todo), lines


# ── self-test ────────────────────────────────────────────────────────────────────────────────────
SYN = '''GENERATORS=(
  "one|python3 .github/scripts/gen-one.py|infra/aws/ rules.yaml"
  "two|python3 .github/scripts/gen-two.py|infra/aws/envs/ .rego"
  "bundles|__BUNDLES__|.rego"
)
DERIVED_OUTPUTS=(
  "out/*.json"
)
  done < <(find x -name 'gen-*opa-bundle*.sh' | sort)
'''


def self_test() -> int:
    failures, cases = [], 0

    def expect(cond: bool, msg: str) -> None:
        nonlocal cases
        cases += 1
        if not cond:
            failures.append(msg)

    def wf(paths: list[str]) -> str:
        return yaml.safe_dump({"on": {"push": {"branches": ["main"], "paths": paths}}})

    want = derived_paths(SYN)
    expect(set(want) == {"**.rego**", "**infra/aws/**", "**rules.yaml**", ".github/scripts/gen-one.py",
                         ".github/scripts/gen-two.py", REGEN_REL, WORKFLOW_REL, "**/gen-*opa-bundle*.sh"},
           f"derived paths: {want}")
    expect(check_paths(SYN, wf(want)) == [], "the derived list itself must pass")
    for p in want:
        errs = check_paths(SYN, wf([q for q in want if q != p]))
        expect(any(e.endswith(f"push paths: {p}") for e in errs), f"dropping {p} must fail, got {errs}")
    expect(any("no generator declares" in e for e in check_paths(SYN, wf(want + ["stray/**"]))),
           "a path no generator declares must fail")
    expect(bool(check_paths(SYN, wf([]))), "a workflow with no paths must fail")

    # The gap this was written for, on the REAL files: remove the source that feeds the crypto inventory.
    regen, workflow = (ROOT / REGEN_REL).read_text(encoding="utf-8"), (ROOT / WORKFLOW_REL).read_text(encoding="utf-8")
    aws = '      - "**openbank-infra/aws/**"\n'
    expect(aws in workflow and any("openbank-infra/aws/" in e for e in check_paths(regen, workflow.replace(aws, ""))),
           "removing openbank-infra/aws/ from the real workflow must fail")
    for bad in ("", 'GENERATORS=(\n)\n', 'GENERATORS=(\n  "a|python3 b/c.py|"\n)\n'):
        try:
            inventory(bad)
            expect(False, f"an unreadable inventory must raise: {bad!r}")
        except ScopeError:
            expect(True, "")

    for name, message in NEEDS_OPA.items():
        with mock.patch("shutil.which", return_value=None):
            expect(stopped_at_opa(name, f"Traceback\n{message}\n"), "a missing opa must be tolerated at the proof")
            expect(not stopped_at_opa(name, "Traceback\nRuntimeError: unrelated crash\n") and not stopped_at_opa(name, ""),
                   "another crash must not pass as a missing opa")
            expect(not stopped_at_opa("other", message), "only the listed generators may stop at the opa proof")
        with mock.patch("shutil.which", return_value="/bin/opa"):
            expect(not stopped_at_opa(name, message), "with opa installed nothing is tolerated")

    # End to end over a synthetic repository: a real generator process, really traced.
    with tempfile.TemporaryDirectory() as t:
        repo = pathlib.Path(t).resolve() / "repo"

        def write(rel: str, text: str) -> None:
            (repo / rel).parent.mkdir(parents=True, exist_ok=True)
            (repo / rel).write_text(text, encoding="utf-8")

        def result(sources: str, body: str) -> list[str]:
            write(REGEN_REL, f'GENERATORS=(\n  "g|python3 .github/scripts/gen-g.py|{sources}"\n)\n'
                             'DERIVED_OUTPUTS=(\n  "derived/*.json"\n)\n')
            write(".github/scripts/gen-g.py", body)
            subprocess.run(["git", "-C", str(repo), "add", "."], check=True, env=hermetic_git_env())
            return [e for e in check_trace(repo)[0] if "NOT_TRACED" not in e]

        for rel in ("src/a.txt", "src/b.txt", "derived/x.json"):
            write(rel, "x")
        subprocess.run(["git", "init", "-q", str(repo)], check=True, env=hermetic_git_env())
        body = "for p in ('src/a.txt', 'src/b.txt', 'derived/x.json'): open(p).read()\nopen('out.txt', 'w').write('x')\n"
        expect(result("src/", body) == [], "a generator that reads only declared sources must pass")
        expect(not (repo / "out.txt").exists(), "the trace must write to the copy, never to the checkout")
        got = result("src/a.txt", body)
        expect(len(got) == 1 and "src/b.txt" in got[0] and "derived/" not in got[0],
               f"an undeclared read must fail and name the file, got {got}")
        got = result("src/", "raise SystemExit(3)\n")
        expect(any("exited 3" in e for e in got), "a generator that dies must fail, not count as clean")
    for f in failures:
        print(f"SELF-TEST FAIL: {f}")
    print(f"SUBJECTS={cases}")
    print(f"self-test: {cases} cases, {len(failures)} failure(s)")
    return 1 if failures else 0


def main(argv: list[str]) -> int:
    if argv == ["--self-test"]:
        return self_test()
    try:
        if argv == ["--check-paths"]:
            regen = (ROOT / REGEN_REL).read_text(encoding="utf-8")
            errs = check_paths(regen, (ROOT / WORKFLOW_REL).read_text(encoding="utf-8"))
            n, lines = len(derived_paths(regen)), []
        elif argv == ["--trace"]:
            errs, n, lines = check_trace(ROOT)
        else:
            print("usage: regen_derived_scope.py --check-paths | --trace | --self-test", file=sys.stderr)
            return 2
    except ScopeError as e:
        errs, n, lines = [str(e)], 0, []
    for line in lines:
        print(f"  {line}")
    print(f"SUBJECTS={n}")
    for e in errs:
        print(f"::error title=regen-derived scope::{e.splitlines()[0]}")
        print("\n".join(e.splitlines()[1:]), end="\n" if "\n" in e else "")
    print(f"regen-derived scope {argv[0]}: {n} subject(s), {len(errs)} finding(s)")
    return 1 if errs else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
