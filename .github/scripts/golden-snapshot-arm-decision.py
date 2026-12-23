#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Decide whether the bot's golden runtime snapshot refresh PR may be armed (ADR-0410).

The Golden runtime checks are not required contexts, so auto-merge alone would not wait
for them. The Golden runtime workflow asks this script after both architectures finish and
acts on the answer. Only a PR that the GitOps App opened from the refresh branch can be
armed. The PR opener and the file names do not prove what a later push contains, so every
commit must be a verified App commit, and the pin files must equal main's with only a newer
snapshot timestamp and new hashes. The green build has already proven those hashes: APT
verifies the archive signature and the build checks each hash.

This script only reads its input. It never calls GitHub and never changes a PR.

Usage: golden-snapshot-arm-decision.py INPUT_DIR TESTED_SHA BUILD_RESULT REPO
INPUT_DIR holds pr.json, files.json, commits.json, and the pin files at the tested head as
debian-snapshot.sources and debian-snapshot.sha256. Main's pins come from this checkout.
Prints `decision=arm|disarm|none`; the reason goes to stderr.
"""
import copy
import importlib.util
import json
from pathlib import Path
import re
import sys

BRANCH = "chore/golden-runtime-snapshot"
AUTHOR = "openbank-gitops-bot[bot]"
# GitHub commits and signs API commits as this user. The author field alone is free text that
# anyone can set to the bot and then sign with their own key.
COMMITTER = "web-flow"
# The merge train updates a stale branch as this App, which adds a merge commit from main.
UPDATER = "openbank-branch-updater[bot]"
CONTEXT = "openbank-infra/docker/golden-runtime"
PINS = [f"{CONTEXT}/debian-snapshot.sha256", f"{CONTEXT}/debian-snapshot.sources"]
MAX_COMMITS = 100  # one API page; a refresh has one commit
ROOT = Path(__file__).resolve().parents[2]
_spec = importlib.util.spec_from_file_location(
    "snapshot_freshness", ROOT / CONTEXT / "check-debian-snapshot-freshness.py")
freshness = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(freshness)


def content_refusal(main, head):
    """Compare (sources, lock) at the tested head with main's."""
    try:
        old, new = (freshness.pins(lock)["trixie"][2] for _, lock in (main, head))
    except ValueError as exc:
        return f"the checksum lock is not valid: {exc}"
    if new <= old:
        return "the snapshot is not newer than main's"
    if main[0].count(f"/{old}/") != 2 or head[0] != main[0].replace(f"/{old}/", f"/{new}/"):
        return "the sources file differs from main in more than the snapshot timestamp"
    if not re.fullmatch(r"(?:[^\n]+\n){3}", head[1]):
        return "the checksum lock is not exactly three lines"
    return None


def commit_refusal(commits, tested):
    if not commits or len(commits) >= MAX_COMMITS or commits[-1]["sha"] != tested:
        return "the commit list does not end at the tested head"
    for commit in commits:
        author = (commit["author"] or {}).get("login")
        update = author == UPDATER and len(commit["parents"]) == 2
        if ((author != AUTHOR and not update)
                or (commit["committer"] or {}).get("login") != COMMITTER
                or commit["commit"]["verification"]["verified"] is not True):
            return f"commit {commit['sha'][:12]} is not a verified commit of the GitOps App or a branch update"
    return None


def refusal(pr, files, commits, main, head_pins, tested, result, repo):
    if result != "success":
        return f"the golden runtime build result is {result}"
    if pr["draft"] or any(label["name"].lower() == "blocked" for label in pr["labels"]):
        return "the PR is held"
    head = pr["head"]
    if (pr["user"]["login"] != AUTHOR or pr["base"]["ref"] != "main" or head["ref"] != BRANCH
            or (head["repo"] or {}).get("full_name") != repo):
        return "this is not the bot refresh PR"
    if sorted(f["filename"] for f in files) != PINS or any(f["status"] != "modified" for f in files):
        return "the PR changes something other than the two pin files"
    return commit_refusal(commits, tested) or content_refusal(main, head_pins)


def decide(pr, files, commits, main, head_pins, tested, result, repo):
    if pr["state"] != "open" or pr["head"]["sha"] != tested:
        return "none", "the PR is closed or has a newer head, whose own run decides"
    reason = refusal(pr, files, commits, main, head_pins, tested, result, repo)
    if reason is None:
        return "arm", "both architectures passed on this head"
    return ("disarm" if pr["auto_merge"] else "none"), reason


def self_test():
    repo, head = "o/r", "a" * 40
    base_pr = {"state": "open", "draft": False, "labels": [{"name": "dependencies"}], "auto_merge": None,
               "user": {"login": AUTHOR}, "base": {"ref": "main"},
               "head": {"sha": head, "ref": BRANCH, "repo": {"full_name": repo}}}
    pins = [{"filename": name, "status": "modified"} for name in PINS]
    extra = pins + [{"filename": f"{CONTEXT}/Dockerfile", "status": "modified"}]
    armed = {"auto_merge": {"merge_method": "squash"}}
    cases = (
        ("green refresh", {}, pins, "success", "arm"),
        ("red build", {}, pins, "failure", "none"),
        ("red build on an armed PR", armed, pins, "failure", "disarm"),
        ("skipped build", {}, pins, "skipped", "none"),
        ("draft", {"draft": True}, pins, "success", "none"),
        ("blocked label", {"labels": [{"name": "Blocked"}]}, pins, "success", "none"),
        ("closed PR", {"state": "closed"}, pins, "success", "none"),
        ("newer head", {"head": {"sha": "b" * 40}}, pins, "success", "none"),
        ("newer armed head after an old red run", {**armed, "head": {"sha": "b" * 40}}, pins, "failure", "none"),
        ("other author", {"user": {"login": "someone"}}, pins, "success", "none"),
        ("other branch", {"head": {"ref": "feature"}}, pins, "success", "none"),
        ("other base", {"base": {"ref": "release"}}, pins, "success", "none"),
        ("fork", {"head": {"repo": {"full_name": "x/r"}}}, pins, "success", "none"),
        ("deleted fork", {"head": {"repo": None}}, pins, "success", "none"),
        ("extra file", {}, extra, "success", "none"),
        ("extra file on an armed PR", armed, extra, "success", "disarm"),
        ("one pin file only", {}, pins[:1], "success", "none"),
        ("deleted pin file", {}, [pins[0], {**pins[1], "status": "removed"}], "success", "none"),
    )
    old, new = "20261220T000000Z", "20261224T000000Z"

    def sources(timestamp):
        return "".join(f"URIs: https://snapshot.debian.org/archive/{archive}/{timestamp}/\nSigned-By: keyring\n"
                       for archive in ("debian", "debian-security"))

    def lock(timestamp):
        return "".join(f"{'0' * 64}  snapshot.debian.org_archive_{archive}_{timestamp}_dists_{suite}_InRelease\n"
                       for suite, archive in freshness.ARCHIVES.items())

    def commit(login=AUTHOR, verified=True, sha=head, committer=COMMITTER, parents=1):
        return {"sha": sha, "parents": [{}] * parents, "author": {"login": login} if login else None,
                "committer": {"login": committer} if committer else None,
                "commit": {"verification": {"verified": verified}}}
    main_pins, good_pins, good_commits = (sources(old), lock(old)), (sources(new), lock(new)), [commit()]
    evil = sources(new).replace("snapshot.debian.org", "evil.example", 1)
    unsigned = sources(new).replace("Signed-By: keyring", "Trusted: yes", 1)
    refresh = commit(sha="c" * 40)
    thrice = f"# /{old}/\n"
    content_cases = (
        ("merge by a person", [refresh, commit("someone", parents=2)], good_pins),
        ("branch update that is not a merge", [refresh, commit(UPDATER)], good_pins),
        ("branch update signed by a person", [refresh, commit(UPDATER, committer="x", parents=2)], good_pins),
        ("lock without a final newline", good_commits, (sources(new), lock(new).rstrip("\n"))),
        ("person's commit on top", [commit(sha="c" * 40), commit("someone")], good_pins),
        ("person's commit underneath", [commit("someone", sha="c" * 40), commit()], good_pins),
        ("unknown commit author", [commit(None)], good_pins),
        ("bot author signed by a person", [commit(committer="someone")], good_pins),
        ("unknown committer", [commit(committer=None)], good_pins),
        ("unverified commit", [commit(verified=False)], good_pins),
        ("commit list for another head", [commit(sha="c" * 40)], good_pins),
        ("no commits", [], good_pins),
        ("other package host", good_commits, (evil, lock(new))),
        ("signature check removed", good_commits, (unsigned, lock(new))),
        ("extra package source", good_commits, (sources(new) + "Types: deb\n", lock(new))),
        ("older snapshot", good_commits, (sources("20261201T000000Z"), lock("20261201T000000Z"))),
        ("same snapshot", good_commits, main_pins),
        ("lock and sources disagree", good_commits, (sources(new), lock("20261223T000000Z"))),
        ("malformed lock", good_commits, (sources(new), "x\n")),
    )
    failed = 0
    for name, commits, pins_at_head in content_cases:
        got = decide(base_pr, pins, commits, main_pins, pins_at_head, head, "success", repo)[0]
        if got != "none":
            failed += 1
            print(f"FAIL {name}: expected none, got {got}", file=sys.stderr)
    armable = (("branch update by the merge train", [refresh, commit(UPDATER, parents=2)], main_pins, "arm"),
               ("main names the snapshot in a third place", good_commits, (sources(old) + thrice, lock(old)), "none"))
    for name, commits, on_main, expected in armable:
        at_head = (on_main[0].replace(old, new), lock(new))
        got = decide(base_pr, pins, commits, on_main, at_head, head, "success", repo)[0]
        if got != expected:
            failed += 1
            print(f"FAIL {name}: expected {expected}, got {got}", file=sys.stderr)
    for name, edit, files, result, expected in cases:
        pr = copy.deepcopy(base_pr)
        for key, value in edit.items():
            if key == "head":
                pr["head"].update(value)
            else:
                pr[key] = value
        got = decide(pr, files, good_commits, main_pins, good_pins, head, result, repo)[0]
        if got != expected:
            failed += 1
            print(f"FAIL {name}: expected {expected}, got {got}", file=sys.stderr)
    total = len(cases) + len(content_cases) + len(armable)
    print(f"self-test: {total - failed}/{total} cases behave")
    return 1 if failed else 0


def main(argv):
    if argv == ["--self-test"]:
        return self_test()
    if len(argv) != 4:
        print(__doc__, file=sys.stderr)
        return 2
    given = Path(argv[0])
    pr, files, commits = (json.loads((given / f"{name}.json").read_text()) for name in ("pr", "files", "commits"))
    names = ("debian-snapshot.sources", "debian-snapshot.sha256")
    main_pins = tuple((ROOT / CONTEXT / name).read_text() for name in names)
    head_pins = tuple((given / name).read_text() for name in names)
    decision, reason = decide(pr, files, commits, main_pins, head_pins, *argv[1:])
    print(reason, file=sys.stderr)
    print(f"decision={decision}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
