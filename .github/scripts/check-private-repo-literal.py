#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Gate: no tracked file names the private companion app repository.
#
# WHY THIS EXISTS
#   This repository is public; the customer-app repository is not. Its owner/name had spread to
#   33 places across 19 tracked files (workflows, docs, data files) before #18687 moved the
#   functional uses behind the `APP_REPO` repository variable. Prose is the likeliest way back in,
#   and no other gate knows the name — by design, because writing it into a gate would leak it.
#
# HOW IT KNOWS THE NAME WITHOUT CONTAINING IT
#   The forbidden literal is read from the APP_REPO environment variable, which CI sets from the
#   `vars.APP_REPO` repository variable. It never appears in git, and this script never prints it:
#   findings name the file and a match count only.
#
# WHAT IT CHECKS
#   Every tracked file (git ls-files, binary files skipped by git grep -I) is searched for the
#   literal, case-insensitively. Any match is a finding.
#
# WHEN IT SKIPS
#   Without APP_REPO it SKIPS only where the variable cannot exist: a local run, or a pull_request
#   from a fork (GitHub withholds repository variables there). In any other GitHub Actions run a
#   missing variable is a misconfiguration and FAILS — a guard that silently checks nothing in CI
#   is the failure it exists to prevent.
#
# WHAT IT DOES NOT DO
#   It cannot check a name it was not given. It does not search git history, and it does
#   not judge the bare name alone, which is also a public Keycloak client id and OTel service name.
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from gatelib import hermetic_git_env, subjects, subjects_unresolved  # noqa: E402

VALID = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")


def tracked_count(cwd: str = ".") -> int:
    out = subprocess.run(["git", "ls-files", "-z"], cwd=cwd, capture_output=True, check=True)
    return len([p for p in out.stdout.split(b"\0") if p])


def findings(literal: str, cwd: str = ".", env: dict | None = None) -> list:
    """[(path, count)] of tracked files containing `literal`, case-insensitive."""
    out = subprocess.run(["git", "grep", "-I", "-i", "-F", "-c", "-e", literal, "--"],
                         cwd=cwd, env=env, capture_output=True, text=True, check=False)
    if out.returncode not in (0, 1):
        raise RuntimeError(f"git grep failed ({out.returncode}): {out.stderr.strip()}")
    rows = []
    for line in out.stdout.splitlines():
        path, _, n = line.rpartition(":")
        rows.append((path, int(n)))
    return rows


def self_test() -> int:
    fake = "ExampleOrg/private-app-fixture"
    bad = 0
    genv = hermetic_git_env()
    with tempfile.TemporaryDirectory() as d:
        def git(*a):
            subprocess.run(["git", *a], cwd=d, check=True, capture_output=True, env=genv)
        git("init", "-q")
        with open(os.path.join(d, "clean.md"), "w") as f:
            f.write("the private customer-app repository\nopenbank client id only\n")
        git("add", "clean.md")
        for name, want, got in [("clean tree passes", 0, len(findings(fake, d, genv)))]:
            ok = got == want
            print(f"self-test {'ok  ' if ok else 'FAIL'} {name} ({got})")
            bad += not ok
        with open(os.path.join(d, "leak.yml"), "w") as f:
            f.write("repository: " + fake.upper() + "\n")
        with open(os.path.join(d, "untracked.md"), "w") as f:
            f.write(fake + "\n")
        git("add", "leak.yml")
        for name, want, got in [
            ("tracked literal in other case is flagged", ["leak.yml"], [p for p, _ in findings(fake, d, genv)]),
            ("untracked file is not judged", False, "untracked.md" in [p for p, _ in findings(fake, d, genv)]),
        ]:
            ok = got == want
            print(f"self-test {'ok  ' if ok else 'FAIL'} {name} ({got})")
            bad += not ok
    # The real main() paths, run as a subprocess with a controlled environment.
    script = os.path.abspath(__file__)
    base = {k: v for k, v in genv.items()
            if k not in ("APP_REPO", "GITHUB_ACTIONS", "GITHUB_EVENT_NAME", "GITHUB_EVENT_PATH")}

    def run(env, cwd):
        return subprocess.run([sys.executable, script], env={**base, **env}, cwd=cwd,
                              capture_output=True, text=True, check=False)

    with tempfile.TemporaryDirectory() as d:
        subprocess.run(["git", "init", "-q"], cwd=d, check=True, env=genv)
        with open(os.path.join(d, "a.md"), "w") as f:
            f.write("see " + fake.lower() + "\n")
        subprocess.run(["git", "add", "a.md"], cwd=d, check=True, env=genv)

        def event(head, base_repo):
            path = os.path.join(d, f"ev-{head.replace('/', '_')}.json")
            with open(path, "w") as f:
                json.dump({"pull_request": {"head": {"repo": {"full_name": head}},
                                            "base": {"repo": {"full_name": base_repo}}}}, f)
            return path
        fork = {"GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "pull_request",
                "GITHUB_EVENT_PATH": event("someone/fork", "ExampleOrg/public")}
        same = {"GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "pull_request",
                "GITHUB_EVENT_PATH": event("ExampleOrg/public", "ExampleOrg/public")}
        for name, env, want_rc, want_text in [
            ("main: local run without APP_REPO SKIPs", {}, 0, "SKIPPED"),
            ("main: CI push without APP_REPO FAILS", {"GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "push"}, 1, "::error::"),
            ("main: same-repo PR without APP_REPO FAILS", same, 1, "::error::"),
            ("main: fork PR without APP_REPO SKIPs", fork, 0, "SKIPPED"),
            ("main: unreadable event without APP_REPO FAILS",
             {"GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "pull_request", "GITHUB_EVENT_PATH": "/nonexistent"}, 1, "::error::"),
            ("main: tracked hit with APP_REPO set FAILS", {"APP_REPO": fake, "GITHUB_ACTIONS": "true"}, 1, "a.md"),
        ]:
            res = run(env, d)
            ok = res.returncode == want_rc and want_text in res.stdout and fake.lower() not in res.stdout.lower()
            print(f"self-test {'ok  ' if ok else 'FAIL'} {name} (rc={res.returncode})")
            bad += not ok
        subprocess.run(["git", "rm", "-q", "--cached", "a.md"], cwd=d, check=True, env=genv)
        res = run({"APP_REPO": fake, "GITHUB_ACTIONS": "true"}, d)
        ok = res.returncode == 0
        print(f"self-test {'ok  ' if ok else 'FAIL'} main: clean tree with APP_REPO set passes (rc={res.returncode})")
        bad += not ok
    for name, want, got in [
        ("malformed APP_REPO is rejected", False, bool(VALID.match("not-a-repo"))),
        ("owner/name APP_REPO is accepted", True, bool(VALID.match(fake))),
    ]:
        ok = got == want
        print(f"self-test {'ok  ' if ok else 'FAIL'} {name} ({got})")
        bad += not ok
    print("self-test:", "all cases OK" if not bad else f"{bad} case(s) FAILED")
    return 1 if bad else 0


def is_fork_pr(env) -> bool:
    """True only for a pull_request whose head repository differs from the base repository."""
    if env.get("GITHUB_EVENT_NAME") not in ("pull_request", "pull_request_target"):
        return False
    try:
        with open(env.get("GITHUB_EVENT_PATH", ""), encoding="utf-8") as f:
            pr = json.load(f)["pull_request"]
        return pr["head"]["repo"]["full_name"] != pr["base"]["repo"]["full_name"]
    except (OSError, ValueError, KeyError, TypeError):
        return False  # unreadable event: not provably a fork, so do not skip


def main() -> int:
    if "--self-test" in sys.argv:
        return self_test()
    literal = os.environ.get("APP_REPO", "").strip()
    if not literal:
        if os.environ.get("GITHUB_ACTIONS") == "true" and not is_fork_pr(os.environ):
            print("::error::check-private-repo-literal: APP_REPO is empty in a GitHub Actions run that "
                  "is not a fork PR — vars.APP_REPO is missing or not wired to this job; nothing could be checked")
            return 1
        print("::warning::check-private-repo-literal: APP_REPO is not set (local run or fork PR) — "
              "SKIPPED, nothing was checked. CI sets it from vars.APP_REPO.")
        subjects_unresolved("APP_REPO not available (local run or fork PR)")
        return 0
    if not VALID.match(literal):
        print("::error::check-private-repo-literal: APP_REPO is not <owner>/<name>; refusing to judge")
        return 1
    rows = findings(literal)
    subjects(tracked_count())
    for path, n in rows:
        print(f"::error file={path}::{path} names the private app repository ({n} match(es)); "
              "use neutral wording, or `vars.APP_REPO` in a workflow (value not echoed)")
    print(f"check-private-repo-literal: {len(rows)} file(s) with findings.")
    return 1 if rows else 0


if __name__ == "__main__":
    sys.exit(main())
