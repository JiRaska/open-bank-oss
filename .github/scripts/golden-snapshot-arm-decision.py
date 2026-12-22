#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Decide whether the bot's golden runtime snapshot refresh PR may be armed (ADR-0410).

The Golden runtime checks are not required contexts, so auto-merge alone would not wait
for them. The Golden runtime workflow asks this script after both architectures finish and
acts on the answer. Only a PR that the GitOps App opened from the refresh branch, and that
changes nothing except the two pin files, can be armed.

This script only reads its input. It never calls GitHub and never changes a PR.

Usage: golden-snapshot-arm-decision.py PR_JSON FILES_JSON TESTED_SHA BUILD_RESULT REPO
Prints `decision=arm|disarm|none`; the reason goes to stderr.
"""
import copy
import json
from pathlib import Path
import sys

BRANCH = "chore/golden-runtime-snapshot"
AUTHOR = "openbank-gitops-bot[bot]"
CONTEXT = "openbank-infra/docker/golden-runtime"
PINS = [f"{CONTEXT}/debian-snapshot.sha256", f"{CONTEXT}/debian-snapshot.sources"]


def refusal(pr, files, result, repo):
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
    return None


def decide(pr, files, tested, result, repo):
    if pr["state"] != "open" or pr["head"]["sha"] != tested:
        return "none", "the PR is closed or has a newer head, whose own run decides"
    reason = refusal(pr, files, result, repo)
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
    failed = 0
    for name, edit, files, result, expected in cases:
        pr = copy.deepcopy(base_pr)
        for key, value in edit.items():
            if key == "head":
                pr["head"].update(value)
            else:
                pr[key] = value
        got = decide(pr, files, head, result, repo)[0]
        if got != expected:
            failed += 1
            print(f"FAIL {name}: expected {expected}, got {got}", file=sys.stderr)
    print(f"self-test: {len(cases) - failed}/{len(cases)} cases behave")
    return 1 if failed else 0


def main(argv):
    if argv == ["--self-test"]:
        return self_test()
    if len(argv) != 5:
        print(__doc__, file=sys.stderr)
        return 2
    pr, files = (json.loads(Path(path).read_text()) for path in argv[:2])
    decision, reason = decide(pr, files, *argv[2:])
    print(reason, file=sys.stderr)
    print(f"decision={decision}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
