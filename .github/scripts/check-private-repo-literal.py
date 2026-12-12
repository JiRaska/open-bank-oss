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
# WHAT IT DOES NOT DO
#   Without APP_REPO (a local run, or a fork PR that cannot read repository variables) it SKIPS,
#   loudly — it cannot check a name it was not given. It does not search git history, and it does
#   not judge the bare name alone, which is also a public Keycloak client id and OTel service name.
import os
import re
import subprocess
import sys
import tempfile

VALID = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")


def findings(literal: str, cwd: str = ".") -> list:
    """[(path, count)] of tracked files containing `literal`, case-insensitive."""
    out = subprocess.run(["git", "grep", "-I", "-i", "-F", "-c", "-e", literal, "--"],
                         cwd=cwd, capture_output=True, text=True, check=False)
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
    with tempfile.TemporaryDirectory() as d:
        def git(*a):
            subprocess.run(["git", *a], cwd=d, check=True, capture_output=True)
        git("init", "-q")
        with open(os.path.join(d, "clean.md"), "w") as f:
            f.write("the private customer-app repository\nopenbank client id only\n")
        git("add", "clean.md")
        for name, want, got in [("clean tree passes", 0, len(findings(fake, d)))]:
            ok = got == want
            print(f"self-test {'ok  ' if ok else 'FAIL'} {name} ({got})")
            bad += not ok
        with open(os.path.join(d, "leak.yml"), "w") as f:
            f.write("repository: " + fake.upper() + "\n")
        with open(os.path.join(d, "untracked.md"), "w") as f:
            f.write(fake + "\n")
        git("add", "leak.yml")
        for name, want, got in [
            ("tracked literal in other case is flagged", ["leak.yml"], [p for p, _ in findings(fake, d)]),
            ("untracked file is not judged", False, "untracked.md" in [p for p, _ in findings(fake, d)]),
        ]:
            ok = got == want
            print(f"self-test {'ok  ' if ok else 'FAIL'} {name} ({got})")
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


def main() -> int:
    if "--self-test" in sys.argv:
        return self_test()
    literal = os.environ.get("APP_REPO", "").strip()
    if not literal:
        print("::warning::check-private-repo-literal: APP_REPO is not set (local run or fork PR) — "
              "SKIPPED, nothing was checked. CI sets it from vars.APP_REPO.")
        return 0
    if not VALID.match(literal):
        print("::error::check-private-repo-literal: APP_REPO is not <owner>/<name>; refusing to judge")
        return 1
    rows = findings(literal)
    for path, n in rows:
        print(f"::error file={path}::{path} names the private app repository ({n} match(es)); "
              "use neutral wording, or `vars.APP_REPO` in a workflow (value not echoed)")
    print(f"check-private-repo-literal: {len(rows)} file(s) with findings.")
    return 1 if rows else 0


if __name__ == "__main__":
    sys.exit(main())
