#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""Which main commit builds the services of a merge batch.

The merge train lands each member as its own commit, seconds apart, and every commit starts its
own Services CI run. Members that touch a shared library each build the whole fleet, so a batch
of three paid for the fleet three times. Here every commit but the last DEFERS its service
builds, and the last one builds everything changed since the last commit that did not defer.

THE RULE IS A PURE FUNCTION OF GIT HISTORY. A commit defers to its first-parent child when the
child landed at most GAP_SECONDS later. Nothing about run state enters it, so the deferring run,
the run that covers it, the deploy handoff and the evidence resolver all reach the same answer
at any later time; there is no window in which one run skips and the other does not know.
Measured on 1392 main commits (2026-11-26..12-26): 540 gaps are within 60 s, 537 of them within
30 s, and only 6 fall between 60 s and 120 s.

A commit never defers when
  * it changes an Admin UI pact or a dependency-verification input. Those have their own
    exact-commit proof (publication-ready, verification-metadata) that a later commit's run
    does not repeat, so its services must be built beside it;
  * the child changes a file this rule is made of (or either commit lacks one): the two runs
    might then apply different rules, and a commit could be covered by neither;
  * it is every MAX_BATCH-th commit of an unbroken chain, so continuous merging cannot postpone
    builds for ever (the starvation of issue #3390).
A run that should defer also checks that the child HAS a run, and builds when it does not. The
child's scope includes the commit either way, but nobody may ever run it, so the deploy handoff
asks the run itself: a run that built services deploys them, whatever the rule says.

A deferred commit with service changes reports no `all-green`; one that selects no service of its
own still does, because that verdict is complete. The direct deploy handoff needs a successful
RUN, so one red service in the last commit holds the direct deploy of the whole batch. The
scheduled reconcile, which judges each service alone, picks up the others.

The scope of a batch is expressed as a throwaway commit whose only parent is the last covered
commit and whose tree is the batch tip. `HEAD~1..HEAD` on it is the whole batch, so the
selectors, which all read exactly that range, run unchanged. A deferred commit gets an empty one.

  service-ci-main-batch.py scope        # Services CI: GITHUB_OUTPUT lines for HEAD
  service-ci-main-batch.py handoff-commit <sha>   # auto-deploy: the throwaway commit to diff
Tests: test-service-ci-main-batch.py
"""
from __future__ import annotations

import functools
import json
import os
import re
import runpy
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from pathlib import Path

GAP_SECONDS = 60
SETTLE_SECONDS = GAP_SECONDS + 20
MAX_BATCH = 15  # below the 20 commits the merge train searches for a verdict on main
HISTORY = 5000
MAIN = "refs/remotes/origin/main"
RULE_FILES = (".github/scripts/service-ci-main-batch.py", ".github/scripts/derive-verification-modules.py",
              ".github/workflows/services-ci.yml")
ADMIN_UI_PACT = re.compile(r"pacts/openbank-admin-ui-openbank-[a-z0-9-]+\.json")
SELECTOR = ".github/scripts/service-ci-select-modules.sh"
BUILD_JOB = re.compile(r"build \((openbank-[a-z0-9-]+)\) / \1 \(build\)")
VERIFICATION = runpy.run_path(str(Path(__file__).with_name("derive-verification-modules.py")))


def git(*args: str, timeout: float = 60, **kwargs) -> str:
    return subprocess.run(["git", *args], check=True, capture_output=True, text=True,
                          timeout=timeout, **kwargs).stdout


@functools.lru_cache(maxsize=8)
def _chain(ref_sha: str) -> tuple[tuple[tuple[str, int], ...], dict[str, int]]:
    """First-parent history of ref_sha, oldest first, with commit times and positions."""
    rows = [line.split() for line in
            git("log", "--first-parent", f"--max-count={HISTORY}", "--format=%H %ct", ref_sha).splitlines()]
    chain = tuple((sha, int(when)) for sha, when in reversed(rows))
    return chain, {sha: index for index, (sha, _) in enumerate(chain)}


@functools.lru_cache(maxsize=HISTORY)
def _rule_blobs(sha: str) -> tuple[str, ...] | None:
    try:
        return tuple(git("rev-parse", "--verify", "--quiet", f"{sha}:{path}").strip() for path in RULE_FILES)
    except subprocess.CalledProcessError:
        return None


@functools.lru_cache(maxsize=HISTORY)
def _needs_own_run(sha: str) -> bool:
    paths = git("diff", "--no-renames", "--name-only", f"{sha}^", sha).splitlines()
    return any(ADMIN_UI_PACT.fullmatch(path) or path in VERIFICATION["SHARED_FILES"]
               or path.startswith("build-logic/") or VERIFICATION["BUILD_FILE"].fullmatch(path)
               for path in paths)


def child_covering(sha: str, ref: str = MAIN) -> str | None:
    """The next main commit when `sha` leaves its service builds to it, else None."""
    chain, position = _chain(git("rev-parse", "--verify", f"{ref}^{{commit}}").strip())
    index = position.get(sha)
    if index is None or index == 0 or index + 1 == len(chain):
        return None

    def close(i: int) -> bool:
        return 0 <= chain[i + 1][1] - chain[i][1] <= GAP_SECONDS

    if not close(index):
        return None
    start = index
    while start > 0 and close(start - 1):
        start -= 1
    if (index - start + 1) % MAX_BATCH == 0:
        return None
    child = chain[index + 1][0]
    rules = _rule_blobs(sha)
    if rules is None or rules != _rule_blobs(child) or _needs_own_run(sha):
        return None
    return child


def scope_parent(sha: str, ref: str = MAIN) -> str:
    """The newest ancestor whose own run covers itself: `sha` answers for everything after it."""
    parent = git("rev-parse", "--verify", f"{sha}^").strip()
    while child_covering(parent, ref) is not None:
        parent = git("rev-parse", "--verify", f"{parent}^").strip()
    return parent


def diff_commit(sha: str, ref: str = MAIN, *, deferred: bool | None = None) -> str:
    if deferred is None:
        deferred = child_covering(sha, ref) is not None
    parent = sha if deferred else scope_parent(sha, ref)
    if parent == git("rev-parse", "--verify", f"{sha}^").strip():
        return sha
    identity = {f"GIT_{role}_{field}": value for role in ("AUTHOR", "COMMITTER")
                for field, value in (("NAME", "services-ci"), ("EMAIL", "services-ci@invalid"))}
    return git("commit-tree", f"{sha}^{{tree}}", "-p", parent, "-m", f"batch scope of {sha}",
               env={**os.environ, **identity}).strip()


def _api(path: str, **query) -> dict:
    request = urllib.request.Request(
        f"{os.environ.get('GITHUB_API_URL', 'https://api.github.com')}/repos/"
        f"{os.environ.get('GITHUB_REPOSITORY', '')}/actions/{path}?{urllib.parse.urlencode(query)}",
        headers={"Authorization": f"Bearer {os.environ.get('GH_TOKEN', '')}",
                 "Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(request, timeout=20) as response:
        return json.load(response)


def run_built_services(run_id: int, attempt: int) -> bool:
    """Did this run build any service? Unreadable raises: an empty deploy must not be a guess."""
    page = 1
    while True:
        for retry in range(3):
            try:
                body = _api(f"runs/{int(run_id)}/attempts/{int(attempt)}/jobs", per_page=100, page=page)
                break
            except (OSError, ValueError):
                if retry == 2:
                    raise
                time.sleep(5)
        jobs = body["jobs"]
        if any(BUILD_JOB.fullmatch(job["name"]) and job["conclusion"] == "success" for job in jobs):
            return True
        if len(jobs) < 100:
            return False
        page += 1


def handoff_commit(sha: str, run: dict, ref: str = MAIN) -> str:
    """The commit whose HEAD~1..HEAD diff is what the completed run of `sha` answers for."""
    if run["head_sha"] != sha:
        raise ValueError("the workflow_run event is about another commit")
    deferred = child_covering(sha, ref) is not None and not run_built_services(run["id"], run["run_attempt"])
    return diff_commit(sha, ref, deferred=deferred)


def child_has_run(child: str) -> bool:
    """False on any doubt: the caller then builds, which is only more work."""
    for attempt in range(3):
        try:
            runs = _api("workflows/services-ci.yml/runs", head_sha=child, event="push",
                        branch="main", per_page=5)["workflow_runs"]
            if any(run["head_sha"] == child and run["event"] == "push" for run in runs):
                return True
        except (OSError, ValueError, KeyError, TypeError) as error:
            print(f"::notice::Cannot read the runs of {child}: {type(error).__name__}")
        if attempt < 2:
            time.sleep(5)
    return False


def select(commit: str) -> set[str]:
    """What the unchanged push selector picks for the diff of one commit."""
    with tempfile.TemporaryDirectory(prefix="batch-scope-") as directory:
        tree, out = os.path.join(directory, "tree"), os.path.join(directory, "out")
        os.mkdir(out)
        git("worktree", "add", "--quiet", "--detach", tree, commit, timeout=120)
        try:
            env = {**os.environ, "EVENT_NAME": "push", "SELECT_OUT": out,
                   "GITHUB_OUTPUT": os.path.join(out, "ignored"), "REQUESTED_SERVICE": ""}
            subprocess.run(["bash", SELECTOR], cwd=tree, env=env, check=True, timeout=300)
            return set(Path(out, "changed.txt").read_text().split())
        finally:
            git("worktree", "remove", "--force", tree)


def scope(own: set[str], sha: str, ref: str = MAIN) -> tuple[bool, set[str]]:
    """(deferred, services) for the run of `sha`, given what its own diff selected."""
    child = child_covering(sha, ref)
    if child is not None:
        if child_has_run(child):
            print(f"Decision: service builds of {sha} are deferred to {child}, whose scope includes them.")
            return True, set()
        print(f"::warning::{child} has no Services CI run yet; {sha} builds its own services.")
    commit = diff_commit(sha, ref, deferred=False)
    if commit == sha:
        return False, own
    print(f"Decision: this run also covers the deferred commits after {scope_parent(sha, ref)}.")
    return False, own | select(commit)


def main(argv: list[str]) -> int:
    if len(argv) == 2 and argv[0] == "handoff-commit" and re.fullmatch(r"[0-9a-f]{40}", argv[1]):
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
        print(handoff_commit(argv[1], event["workflow_run"]))
        return 0
    if argv != ["scope"]:
        print("usage: service-ci-main-batch.py scope | handoff-commit <sha>", file=sys.stderr)
        return 2
    own = set(json.loads(os.environ["OWN_SERVICES"]))
    sha = git("rev-parse", "HEAD").strip()
    # Until this has passed, the next commit of the batch may not be on main yet.
    wait = int(git("log", "-1", "--format=%ct", sha)) + SETTLE_SECONDS - time.time()
    if wait > 0:
        time.sleep(min(wait, SETTLE_SECONDS))
    git("fetch", "--no-tags", "--force", "origin", f"+refs/heads/main:{MAIN}", timeout=120)
    deferred, services = scope(own, sha)
    # A commit that selects nothing itself has a complete verdict; only the others are renamed.
    lines = [f"deferred={str(deferred and bool(own)).lower()}", f"services={json.dumps(sorted(services), separators=(',', ':'))}",
             f"any={str(bool(services)).lower()}"]
    print("\n".join(lines))
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write("\n".join(lines) + "\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
