#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""A GitOps image pin may only move FORWARD along main's history — never back.

WHY THIS EXISTS
---------------
`auto-deploy.yml` rewrites every selected service's pin to `sandbox-<source sha>` of the commit
whose build just finished (its line ~730: `TAG="sandbox-${SHA}"`), against whatever `main` holds
at that moment. Builds do not finish in commit order. So a deploy PR for an OLDER source commit,
opened after a NEWER commit's deploy PR already merged, rewrites main's newer pins to its older
ones — and nothing refuses it: git sees an ordinary edit (the PR's base already held the newer
pin, so there is no textual conflict), every job is green, and `supersede-deploy-prs.sh` compares
a new deploy PR only against OTHER OPEN deploy PRs, never against the pins main already carries.
Measured 2026-11-03: deploy PR #14579 pinned 34 services to one source sha; for 22 of them main's
pin was already a DESCENDANT of that sha — merging it would have rolled 22 services back while
carrying 12 forward, and every check on it was green. The owner's rule is "no downgrades, ever";
an explicit revert after a failure is allowed, as an explicit revert.

THE RULE
--------
For every `image: ...:sandbox-<sha>` line changed by the PR under `openbank-infra/gitops/`,
the NEW sha must be a descendant of (or equal to) the sha LIVE MAIN holds for that image NOW —
not the one at the PR's merge-base. That distinction is the whole defect: measured on #14579,
every one of its 34 moves is forward against its merge-base and 22 are backward against live
main, because newer deploys landed after the PR was cut. (Today only a textual conflict on the
same line stops such a PR, and an update-branch or a rebase that keeps the PR's side removes
even that.) Live main is read with `git show <live ref>:<path>` when the ref is present, else a
depth-1 fetch of the base branch, else the contents API; if none answers, the pin is UNKNOWN.
Ancestry is decided by history —
`git merge-base --is-ancestor` when both commits are present locally, the GitHub compare API
otherwise. The three other answers all fail the gate:

  behind    the new pin is an ANCESTOR of the old one: a downgrade.
  diverged  neither contains the other: not a deploy of main at all.
  repinned  same source sha, different digest or run suffix (see below).
  unparsed  a changed sandbox `image:` line the gate cannot read.
  unknown   a sha that cannot be resolved, or an API error: fail CLOSED. A pin that cannot be
            placed in history cannot be shown not to be a rollback, and the cost of being
            wrong is a silent rewind of a running service.

The FULL pin is compared, not only its source sha: the same sha with a different `-run<n>` suffix
or `@sha256:` digest is another image under an unchanged name, which history cannot order, so it
fails as `repinned`. A changed `image:` line that is a sandbox pin (it says `sandbox-`, or that
image was a sandbox pin before) but that the pin regex cannot read fails as `unparsed` — a shape
the gate cannot judge is never skipped. Third-party images are out of scope.

A never-built first-deploy placeholder has no commit ancestry to compare. Its exact full pin may be
replaced only when live main records it in `fleet-attestation-placeholders.txt`, and the new source
commit is an ancestor of (or equal to) that same live main. This evidence is never read from the PR.
An unreadable allowlist or live main, a different old digest/run suffix, or a source outside main fails
closed. The ordinary full-pin comparison runs first, so registry changes and repinning stay blocked.

A third escape is an external-source rebase: when the OLD `sandbox-<sha>` is not a commit in
THIS repository, the image is listed in `deploy-coverage-baseline.txt` (today the pricing
images, built from a separate repository), and the NEW sha does resolve here, ancestry cannot
be proved and the gate would otherwise fail closed forever. Same-repo images never take this
path.

The other escape is explicit: the PR labelled `deploy-revert` may move pins backward (reported as
a notice, never silently). A merge-train carrier carries no labels of its own, so for a VERIFIED
carrier the label is read from every member. The branch name and the `PR-Number:` trailers are
both author-controlled, so verification is the train's own (as check-security-checklist's
run_carrier): merge_train_carrier.is_verified_carrier on the live PR, carrier_members over
base..head (only the train's member/regen commits), and the App's `merge-train/record` status on
exactly that head naming exactly its tree. A `train/*` head that fails any of these is judged on
its OWN labels like any PR. A label that cannot be read counts as absent. Reading labels needs
`gh` + GH_TOKEN; when that is unavailable the PR is treated as unlabelled, the failing direction.

On a push to `main` there is nothing left to block; the gate counts its subjects and exits 0.

WHAT IT DOES NOT DO
-------------------
It does not decide WHICH services a deploy PR should pin (that is `auto-deploy.yml`'s selection
and `supersede-deploy-prs.sh`'s coverage check), nor whether a hold applies (`check-deploy-holds.py`).
It only guarantees that whatever a PR pins, it never pins backward unannounced.

Usage:
  check-deploy-pin-monotonic.py --root . --base "$PR_DIFF_BASE"     # gate
  check-deploy-pin-monotonic.py --self-test                          # falsify every verdict, no network
"""
from __future__ import annotations

import argparse
import contextlib
import io
import itertools
import os
import pathlib
import re
import shutil
import signal
import subprocess
import sys
import tempfile
from typing import Callable

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import merge_train_carrier as carrier_lib  # sibling module; scripts run as files

PIN_RE = re.compile(r"^\s*(?:-\s*)?image:\s*['\"]?(?P<image>[^\s'\"@]+?):sandbox-(?P<sha>[0-9a-f]{7,40})"
                    r"(?P<rest>(?:-run[0-9]+)?(?:@sha256:[0-9a-f]{64})?)['\"]?\s*$")
# A sandbox TAG anywhere on a line (any key syntax): `sandbox-` + hex, not part of a longer word,
# so prose like an `openbank-sandbox-db-backups` bucket name is not one. Case-insensitive on purpose:
# an upper-case sha the pin regex refuses must still be caught here, not skipped.
SANDBOX_TAG_RE = re.compile(r"(?<![A-Za-z0-9_.-])sandbox-[0-9a-fA-F]{7,40}(?![0-9a-zA-Z])")
IMAGE_LINE_RE = re.compile(r"^\s*(?:-\s*)?image:\s*['\"]?(?P<ref>[^\s'\"]*)")
PIN_ROOT = "openbank-infra/gitops"
FIRST_DEPLOY_PLACEHOLDERS = ".github/scripts/fleet-attestation-placeholders.txt"
EXTERNAL_SOURCE_BASELINE = ".github/scripts/deploy-coverage-baseline.txt"
REVERT_LABEL = "deploy-revert"

OK, DOWNGRADE, DIVERGED, UNKNOWN, REPINNED, UNPARSED = "ok", "downgrade", "diverged", "unknown", "repinned", "unparsed"
ANCESTRY_UNAVAILABLE = "ancestry-unavailable"


def image_name(ref: str) -> str:
    """Last path segment of an image reference, without tag or digest."""
    return ref.split("@", 1)[0].rsplit("/", 1)[-1].split(":", 1)[0]


def git_environment() -> dict[str, str]:
    env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
    env.update(GIT_TERMINAL_PROMPT="0", GIT_NO_REPLACE_OBJECTS="1")
    return env


def git(root: str, *args: str, check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(["git", "-C", root, *args], text=True, encoding="utf-8", errors="replace",
                          capture_output=True, check=check, env=git_environment())


DUPLICATE = ("", "", "<duplicate>")   # one manifest pins the same image name to two different values


def full_pins_in_text(text: str) -> dict[str, tuple[str, str, str]]:
    """image name -> (source sha, rest of the pin: `-run<n>` + `@sha256:` digest, full repository path).
    An image name pinned to two DIFFERENT values in one manifest maps to DUPLICATE, never to whichever
    line came last — a dict that kept the last writer would let one line hide another."""
    out: dict[str, tuple[str, str, str]] = {}
    for line in text.splitlines():
        m = PIN_RE.match(line)
        if m:
            name = m.group("image").rsplit("/", 1)[-1]
            val = (m.group("sha"), m.group("rest"), m.group("image"))
            out[name] = val if out.get(name, val) == val else DUPLICATE
    return out


def pins_in_text(text: str) -> dict[str, str]:
    """image name -> source sha for every sandbox pin line in one manifest."""
    return {k: v[0] for k, v in full_pins_in_text(text).items()}


def added_lines(root: str, base: str, path: str) -> list[str]:
    """Every line the PR added to `path` — the gate judges each of these, not a per-name summary."""
    diff = git(root, "diff", "--text", "-U0", f"{base}...HEAD", "--", path, check=False).stdout
    return [ln[1:] for ln in diff.splitlines() if ln.startswith("+") and not ln.startswith("+++")]


def full_pins_at(root: str, rev: str, path: str) -> dict[str, tuple[str, str, str]]:
    r = git(root, "show", f"{rev}:{path}", check=False)
    return full_pins_in_text(r.stdout) if r.returncode == 0 else {}


def pins_at(root: str, rev: str, path: str) -> dict[str, str]:
    r = git(root, "show", f"{rev}:{path}", check=False)
    return pins_in_text(r.stdout) if r.returncode == 0 else {}


def placeholder_pins_at(root: str, rev: str) -> set[tuple[str, str, str]] | None:
    """Exact pins independently recorded as never-built first-deploy placeholders on live main."""
    r = git(root, "show", f"{rev}:{FIRST_DEPLOY_PLACEHOLDERS}", check=False)
    if r.returncode != 0:
        return None
    # The evidence file carries one bare image reference per line, unlike a GitOps `image:` entry.
    evidence = "\n".join(line if PIN_RE.match(line) else "image: " + line for line in r.stdout.splitlines())
    return set(full_pins_in_text(evidence).values())


def count_subjects(root: str) -> int:
    n = 0
    for p in pathlib.Path(root, PIN_ROOT).rglob("*.y*ml"):
        try:
            n += len(pins_in_text(p.read_text(errors="replace")))
        except OSError:
            pass
    return n


def live_ref(root: str, branch: str) -> str | None:
    """Resolve the current branch tip once, before subsequent reads or fetches."""
    ref = f"refs/remotes/origin/{branch}"
    resolved = git(root, "rev-parse", "--verify", "-q", f"{ref}^{{commit}}", check=False)
    if resolved.returncode == 0:
        return resolved.stdout.strip()
    fetched = git(root, "fetch", "-q", "--depth=1", "origin", branch, check=False)
    if fetched.returncode != 0:
        return None
    resolved = git(root, "rev-parse", "--verify", "-q", "FETCH_HEAD^{commit}", check=False)
    return resolved.stdout.strip() if resolved.returncode == 0 else None


def live_pins_api(repo: str, branch: str, path: str) -> dict[str, tuple[str, str, str]] | None:
    try:
        r = subprocess.run(["gh", "api", "-H", "Accept: application/vnd.github.raw", f"repos/{repo}/contents/{path}?ref={branch}"],
                           text=True, capture_output=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired):
        return None
    return full_pins_in_text(r.stdout) if r.returncode == 0 else None


def tree_pins(root: str, rev: str) -> dict[str, set[tuple[str, str, str]]] | None:
    """image name -> every distinct pin for it anywhere under PIN_ROOT at `rev` (None if unreadable).
    A pin is judged against the whole tree, so moving it to a new or renamed manifest is no escape."""
    r = git(root, "grep", "-h", "-I", "-e", "sandbox-", rev, "--", PIN_ROOT, check=False)
    if r.returncode not in (0, 1):
        return None
    out: dict[str, set[tuple[str, str, str]]] = {}
    for line in r.stdout.splitlines():
        m = PIN_RE.match(line)
        if m:
            out.setdefault(m.group("image").rsplit("/", 1)[-1], set()).add((m.group("sha"), m.group("rest"), m.group("image")))
    return out


def changed_manifests(root: str, base: str) -> list[str]:
    r = git(root, "diff", "--no-renames", "--name-only", f"{base}...HEAD", "--", PIN_ROOT)
    return [p for p in r.stdout.split("\n") if p.strip()]


def ancestry_local(root: str, old: str, new: str) -> str | None:
    """OK/DOWNGRADE/DIVERGED from local history, or None when either commit is not present."""
    for sha in (old, new):
        if git(root, "cat-file", "-e", f"{sha}^{{commit}}", check=False).returncode != 0:
            return None
    # A POSITIVE answer is proof in any checkout. A NEGATIVE one is evidence only in a complete history.
    # In a shallow checkout (the gates run at fetch-depth 1 plus a few targeted fetches) both commits can
    # be present as objects while the path between them is cut at the shallow boundary, so
    # `--is-ancestor` answers "no" in BOTH directions for a plain forward move — which used to be
    # reported as DIVERGED (#16696: ec4e56af -> 19698b6d, a forward move on main).
    # Completeness is therefore read on BOTH sides of the answers it vouches for: another gate of the
    # shard may complete this shared checkout at any moment, or cut it with a `--depth=1` fetch. A check
    # made only afterwards vouched for answers given while the history was still cut (#20654, #20656). If
    # it was cut on either side, ask once more: the history may be complete by now. Still cut is not
    # diverged: defer to the API.
    for _attempt in range(2):
        complete = not is_shallow(root)
        if git(root, "merge-base", "--is-ancestor", old, new, check=False).returncode == 0:
            return OK
        if git(root, "merge-base", "--is-ancestor", new, old, check=False).returncode == 0:
            return DOWNGRADE
        if complete and not is_shallow(root):
            return DIVERGED
    return None


def is_shallow(root: str) -> bool:
    r = git(root, "rev-parse", "--is-shallow-repository", check=False)
    return r.returncode != 0 or r.stdout.strip() != "false"   # cannot tell -> treat as incomplete


def resolve_ancestry(root: str, repo: str, old: str, new: str,
                     api: Callable[[str, str, str], str] | None = None,
                     hydrate: Callable[[], bool] | None = None) -> str:
    """Local history when it can PROVE the answer, else the compare API, else UNKNOWN (never DIVERGED)."""
    local = ancestry_local(root, old, new)
    if local is not None:
        return local
    if hydrate is not None and hydrate():
        local = ancestry_local(root, old, new)
        if local is not None:
            return local
    return (api or ancestry_api)(repo, old, new)


def bounded_fetch(command: list[str], env: dict[str, str], timeout: float = 15) -> bool:
    with subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                          env=env, start_new_session=True) as process:
        try:
            return process.wait(timeout=timeout) == 0
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait()
            return False


def hydrate_main_history(root: str, repo: str, main_sha: str) -> bool:
    """Make one bounded fetch from the workflow checkout's HTTPS origin."""
    if repo != os.environ.get("GITHUB_REPOSITORY") or not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo):
        return False
    if not re.fullmatch(r"[0-9a-f]{40}", main_sha):
        return False
    expected = f"https://github.com/{repo}"
    env = git_environment()
    try:
        top = subprocess.run(
            ["git", "-C", root, "rev-parse", "--show-toplevel"],
            text=True, capture_output=True, timeout=3, check=False, env=env,
        )
        if top.returncode or pathlib.Path(top.stdout.strip()).resolve() != pathlib.Path(root).resolve():
            return False
        origin = subprocess.run(
            ["git", "-C", root, "remote", "get-url", "--all", "origin"],
            text=True, capture_output=True, timeout=3, check=False, env=env,
        )
        if origin.returncode or origin.stdout.splitlines() not in ([expected], [expected + ".git"]):
            return False
        return bounded_fetch(
            ["git", "-C", root, "-c", "core.hooksPath=/dev/null",
             "-c", "protocol.allow=never", "-c", "protocol.https.allow=always",
             "-c", "http.followRedirects=false", "fetch", "--quiet", "--no-tags",
             "--no-recurse-submodules", "--no-write-fetch-head", "--refmap=",
             "--deepen=256", "origin", main_sha],
            env,
        )
    except (OSError, subprocess.TimeoutExpired):
        return False


def ancestry_api(repo: str, old: str, new: str) -> str:
    """Same question asked of GitHub, for the fetch-depth:1 checkout the gates run in."""
    try:
        r = subprocess.run(["gh", "api", f"repos/{repo}/compare/{old}...{new}", "--jq", ".status"],
                           text=True, capture_output=True, timeout=60)
    except subprocess.TimeoutExpired:
        return ANCESTRY_UNAVAILABLE
    except OSError:
        return UNKNOWN
    if r.returncode != 0:
        if re.search(r"^gh: API rate limit exceeded for installation([ .:]|$)", r.stderr, re.MULTILINE):
            return ANCESTRY_UNAVAILABLE
        return UNKNOWN
    status = r.stdout.strip()
    return {"ahead": OK, "identical": OK, "behind": DOWNGRADE, "diverged": DIVERGED}.get(status, UNKNOWN)


def pr_labels(repo: str, number: str) -> set[str] | None:
    try:
        r = subprocess.run(["gh", "pr", "view", number, "--repo", repo, "--json", "labels", "--jq", ".labels[].name"],
                           text=True, capture_output=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if r.returncode != 0:
        return None
    return {x.strip() for x in r.stdout.splitlines() if x.strip()}


def verified_carrier_members(root: str, base: str, repo: str, number: str,
                             fetch_pr: Callable[[str, str], dict | None],
                             fetch_record: Callable[[str, str], str | None]) -> tuple[list[str] | None, str]:
    """The member PR numbers of a VERIFIED merge-train carrier, or (None, why) when this head is not one.

    `GITHUB_HEAD_REF` and commit trailers are both author-controlled: anyone with push access can push a
    `train/…` branch carrying a forged `PR-Number:` trailer. So, as check-security-checklist's
    run_carrier does: the live PR must be the train's own (merge_train_carrier.is_verified_carrier —
    App bot by login, type and id, exact branch, label), its commits must be the train's own member/regen
    commits (carrier_members), and the App's `merge-train/record` on exactly that head must name exactly
    its tree — the one thing a human push cannot produce."""
    pr = fetch_pr(repo, number) if number else None
    if not carrier_lib.is_verified_carrier(pr, repo):
        return None, "head is train/… but the PR is not a verified merge-train carrier"
    head = str((pr.get("head") or {}).get("sha") or "")
    here = git(root, "rev-parse", "HEAD", check=False).stdout.strip()
    here2 = git(root, "rev-parse", "--verify", "-q", "HEAD^2", check=False).stdout.strip()
    if not re.fullmatch(r"[0-9a-f]{40}", head) or head not in (here, here2):
        return None, f"carrier head {head[:12] or '?'} is not the tree under test"
    try:
        members = carrier_lib.carrier_members(
            base, head, cwd=root, repo=repo, branch=str((pr.get("head") or {}).get("ref") or ""))
    except carrier_lib.CarrierError as exc:
        return None, f"carrier members cannot be verified ({exc})"
    recorded = fetch_record(repo, head)
    tree = git(root, "rev-parse", f"{head}^{{tree}}", check=False).stdout.strip()
    if not recorded or recorded != tree:
        return None, f"carrier head {head[:12]} carries no App merge-train/record of its tree"
    return [str(n) for n, _ in members], "verified carrier"


def revert_allowed(root: str, base: str, repo: str, number: str, head_ref: str,
                   labels_of: Callable[[str, str], set[str] | None],
                   fetch_pr: Callable[[str, str], dict | None] = carrier_lib.gh_pr,
                   fetch_record: Callable[[str, str], str | None] = carrier_lib.gh_record_tree) -> tuple[bool, str]:
    """True only when every PR this head stands for carries the revert label. A `train/` head that
    is not a verified carrier is judged on its OWN labels, like any PR."""
    note = ""
    if head_ref.startswith("train/"):
        members, why = verified_carrier_members(root, base, repo, number, fetch_pr, fetch_record)
        if members is not None:
            for m in members:
                labels = labels_of(repo, m)
                if labels is None or REVERT_LABEL not in labels:
                    return False, f"member #{m} is not labelled {REVERT_LABEL}"
            return True, f"every member ({', '.join('#' + m for m in members)}) of the verified carrier is labelled {REVERT_LABEL}"
        note = f"{why}; judged on its own labels: "
        print(f"deploy-pin-monotonic: {why} — judged as an ordinary PR")
    allowed, reason = own_labels_allow(repo, number, labels_of)
    return allowed, note + reason


def own_labels_allow(repo: str, number: str, labels_of: Callable[[str, str], set[str] | None]) -> tuple[bool, str]:
    if not number:
        return False, "no PR number in the environment"
    labels = labels_of(repo, number)
    if labels is None:
        return False, f"labels of #{number} could not be read (treated as unlabelled)"
    if REVERT_LABEL in labels:
        return True, f"#{number} is labelled {REVERT_LABEL}"
    return False, f"#{number} is not labelled {REVERT_LABEL}"


def compare(old: tuple[str, str, str], new: tuple[str, str, str], ancestry: Callable[[str, str], str]) -> str:
    if old[2] != new[2]:
        return REPINNED   # another registry/repository
    if old[0] == new[0] or new[0].startswith(old[0]) or old[0].startswith(new[0]):
        # same source commit: identical pin is OK; another digest/run under it cannot be placed in history
        return OK if old[1] == new[1] else REPINNED
    return ancestry(old[0], new[0])


def commit_resolves(root: str, sha: str) -> bool:
    """True when `sha` names a commit in THIS repository (full or abbreviated)."""
    if not sha or sha == "?":
        return False
    return git(root, "rev-parse", "--verify", "-q", f"{sha}^{{commit}}", check=False).returncode == 0


def external_source_images(root: str) -> set[str]:
    """Images whose source commit lives outside this repository (deploy-coverage debt).

    Pricing is the live case: its GitOps pin uses a `sandbox-<sha>` from the separate
    openbank-pricing repository, so this gate cannot place the OLD sha in OUR history and
    would fail closed on every runtime rebase. The baseline is the same list the coverage
    guard already treats as known debt; a name that leaves the baseline leaves this escape.
    """
    path = pathlib.Path(root, EXTERNAL_SOURCE_BASELINE)
    if not path.is_file():
        return set()
    names: set[str] = set()
    for line in path.read_text(encoding="utf-8").splitlines():
        item = line.split("#", 1)[0].strip()
        if item:
            names.add(item)
    return names


def external_source_rebase(root: str, image: str, old: tuple[str, str, str], new: tuple[str, str, str]) -> bool:
    """Allow a pin move whose OLD source sha is not a commit in this repository.

    The new sha MUST resolve here, so the replacement is a pin this repo can name. Same-repo
    images never take this path: an unresolvable sha there stays UNKNOWN and fails closed.
    """
    short = image.rsplit("/", 1)[-1]
    if short not in external_source_images(root) and image not in external_source_images(root):
        return False
    if commit_resolves(root, old[0]):
        return False
    return commit_resolves(root, new[0])


def judge(root: str, base: str, ancestry: Callable[[str, str], str],
          live_pins: Callable[[str], dict[str, tuple[str, str, str]] | None],
          live_tree: Callable[[], dict[str, set[tuple[str, str, str]]] | None],
          first_deploy: Callable[[tuple[str, str, str], tuple[str, str, str]], bool] = lambda _old, _new: False) -> list[tuple[str, str, str, str, str]]:
    """(path, image, live pin, new pin, verdict) for every pin line the PR added, judged against LIVE main.

    Each ADDED line is judged on its own, against live main — never against the merge-base, since a
    line restating an older pin rewinds a newer one just the same. It is compared with the pin in the
    same manifest on live main, or, where that manifest has none (a new, moved or renamed file), with
    every pin for that name anywhere under PIN_ROOT. A line carrying a sandbox tag the pin regex cannot
    read fails as UNPARSED (whatever its key syntax); the full repository path and digest are part of
    the pin; a name pinned twice differently in one manifest fails closed; and a pin the PR removes
    fails closed unless its manifest is deleted and the image is gone from the whole tree (a
    decommission)."""
    out = []
    tree = live_tree()
    head_tree = tree_pins(root, "HEAD") or {}
    for path in changed_manifests(root, base):
        at_base, after = full_pins_at(root, base, path), full_pins_at(root, "HEAD", path)
        live = live_pins(path)
        known = set(at_base) | set(after) | set(live or {})
        for body in added_lines(root, base, path):
            if body.lstrip().startswith("#"):
                continue   # a YAML comment sets nothing
            m = PIN_RE.match(body)
            if not m:
                im = IMAGE_LINE_RE.match(body)
                if SANDBOX_TAG_RE.search(body) or (im and image_name(im.group("ref")) in known):
                    out.append((path, body.strip(), "?", "?", UNPARSED))   # a pin the gate cannot read
                continue
            image = m.group("image").rsplit("/", 1)[-1]
            new = (m.group("sha"), m.group("rest"), m.group("image"))
            if DUPLICATE in (after.get(image), (live or {}).get(image)):
                out.append((path, image, "?", new[0], UNPARSED))   # two different pins for one name
                continue
            if live is not None and image in live:
                olds = {live[image]}
            elif tree is not None:
                olds = tree.get(image, set())   # empty: image new to main
            else:
                out.append((path, image, "?", new[0], UNKNOWN))   # live main unreadable: fail closed
                continue
            for old in sorted(olds):
                verdict = compare(old, new, ancestry)
                if verdict != OK and first_deploy(old, new):
                    print(f"::notice::{image}: evidenced first-deploy placeholder {old[0] + old[1]} -> {new[0] + new[1]} ({path})")
                    continue
                if verdict == UNKNOWN and external_source_rebase(root, image, old, new):
                    print(f"::notice::{image}: external-source rebase {old[0]} -> {new[0]} ({path}); "
                          f"the old sha is not a commit in this repository")
                    continue
                if verdict != OK:
                    shown = (old[2], new[2]) if verdict == REPINNED and old[2] != new[2] else (old[0] + old[1], new[0] + new[1])
                    out.append((path, image, shown[0], shown[1], verdict))
        still_there = git(root, "cat-file", "-e", f"HEAD:{path}", check=False).returncode == 0
        for image in sorted(set(at_base) - set(after)):
            if still_there or image in head_tree:
                out.append((path, image, at_base[image][0], "(removed)", UNPARSED))   # pin dropped or moved
    return out


def run_gate(root: str, base: str, repo: str, number: str, head_ref: str, event: str, branch: str = "main",
             ancestry: Callable[[str, str], str] | None = None,
             labels_of: Callable[[str, str], set[str] | None] = pr_labels,
             live_pins: Callable[[str], dict[str, tuple[str, str, str]] | None] | None = None,
             live_tree: Callable[[], dict[str, set[tuple[str, str, str]]] | None] | None = None,
             fetch_pr: Callable[[str, str], dict | None] = carrier_lib.gh_pr,
             fetch_record: Callable[[str, str], str | None] = carrier_lib.gh_record_tree,
             live_placeholders: Callable[[], set[tuple[str, str, str]] | None] | None = None,
             live_main_sha: str | None = None) -> int:
    subjects = count_subjects(root)
    print(f"SUBJECTS={subjects}")
    if not base:
        if event == "push":
            print("push to main: nothing left to block; pins counted only.")
            return 0
        print("::error::--base / PR_DIFF_BASE is required on a pull request")
        return 2

    attempted = False

    def try_hydrate() -> bool:
        nonlocal attempted
        if not ref or attempted or not is_shallow(root):
            return False
        attempted = True
        return hydrate_main_history(root, repo, ref)

    def decide(old: str, new: str) -> str:
        return resolve_ancestry(root, repo, old, new, hydrate=try_hydrate)

    ref = live_main_sha if live_main_sha is not None else live_ref(root, branch)
    print(f"live {branch}: {ref or 'not fetchable; falling back to the contents API'}")

    if live_placeholders is None:
        def live_placeholders() -> set[tuple[str, str, str]] | None:
            return placeholder_pins_at(root, ref) if ref is not None else None
    if live_pins is None:
        def live_pins(path: str) -> dict[str, tuple[str, str, str]] | None:
            if ref is not None:
                return full_pins_at(root, ref, path)
            return live_pins_api(repo, branch, path)
    if live_tree is None:
        def live_tree() -> dict[str, set[tuple[str, str, str]]] | None:
            return tree_pins(root, ref) if ref is not None else None   # API mode: no whole-tree view

    def evidenced_first_deploy(old: tuple[str, str, str], new: tuple[str, str, str]) -> bool:
        # compare() has already protected the full new pin against repinning. The old full pin must
        # match live main's independent evidence exactly; the new source must be on that same main.
        return ref is not None and old in (live_placeholders() or set()) and decide(new[0], ref) == OK

    moved = judge(root, base, ancestry or decide, live_pins, live_tree, evidenced_first_deploy)
    bad = [m for m in moved if m[4] != OK]
    for path, image, old, new, verdict in moved:
        print(f"{verdict:9s} {image}: live {old[:8]} -> {new[:8]}  ({path})")
    if not bad:
        print(f"{len(moved)} pin(s) moved, all forward.")
        return 0
    allowed, why = revert_allowed(root, base, repo, number, head_ref, labels_of, fetch_pr, fetch_record)
    if allowed:
        for _path, image, old, new, verdict in bad:
            print(f"::notice::explicit revert: {image} {old[:8]} -> {new[:8]} is {verdict} ({why})")
        return 0
    if all(verdict == ANCESTRY_UNAVAILABLE for _, _, _, _, verdict in bad):
        print("GATE_VERDICT=NOT_EVALUATED")
    for path, image, old, new, verdict in bad:
        if verdict in (UNKNOWN, ANCESTRY_UNAVAILABLE):
            print(f"::error file={path}::{image}: {old[:8]} -> {new[:8]} is NOT_EVALUATED — ancestry could not be "
                  f"determined (commit missing from the checkout and the compare API did not answer). This is NOT a "
                  f"finding that the pin moved backward; the gate fails closed because it cannot show it did not. "
                  f"Re-run the job; if it persists, check that both commits exist on {branch}. {why}.")
            continue
        print(f"::error file={path}::{image}: {old[:8]} -> {new[:8]} is {verdict.upper()} — a deploy may never move a pin "
              f"backward from what main holds now. {why}. Re-dispatch auto-deploy for current main, or label the PR `{REVERT_LABEL}` "
              f"to make the revert explicit.")
    return 1


# ---------------------------------------------------------------------------------------------
# self-test: a real repository with c1 -> c2 -> c3 on main and a diverged branch commit, every
# verdict reached from a pin diff, and the API fallback + label escape driven through stubs.
# ---------------------------------------------------------------------------------------------
def self_test() -> int:
    from unittest.mock import Mock, patch

    fails: list[str] = []

    def check(label: str, cond: bool, detail: str = "") -> None:
        if not cond:
            fails.append(f"{label}: {detail}")

    env = {**os.environ, "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull, "GIT_AUTHOR_NAME": "t",
           "GIT_AUTHOR_EMAIL": "t@example.invalid", "GIT_COMMITTER_NAME": "t", "GIT_COMMITTER_EMAIL": "t@example.invalid"}
    env.pop("GIT_INDEX_FILE", None)
    env.pop("GIT_DIR", None)

    with tempfile.TemporaryDirectory() as root:
        def g(*a: str) -> str:
            return subprocess.run(["git", "-C", root, "-c", "commit.gpgsign=false", *a], text=True,
                                  capture_output=True, check=True, env=env).stdout.strip()

        manifest = pathlib.Path(root, PIN_ROOT, "components/svc-a/svc-a.yaml")
        other = pathlib.Path(root, PIN_ROOT, "components/svc-b/svc-b.yaml")

        def write_pins(a: str, b: str = "cafe0001", digest: str = "0" * 64, raw_a: str = "") -> None:
            manifest.parent.mkdir(parents=True, exist_ok=True)
            other.parent.mkdir(parents=True, exist_ok=True)
            line = raw_a or f"      image: registry.example/openbank-svc-a:sandbox-{a}@sha256:{digest}\n"
            manifest.write_text("spec:\n  containers:\n    - name: svc-a\n" + line)
            other.write_text(f"spec:\n  containers:\n    - name: svc-b\n      image: registry.example/openbank-svc-b:sandbox-{b}\n")

        g("init", "-q", "-b", "main")
        pathlib.Path(root, "x.txt").write_text("1\n")
        g("add", "-A"); g("commit", "-q", "-m", "c1"); c1 = g("rev-parse", "HEAD")
        pathlib.Path(root, "x.txt").write_text("2\n")
        g("add", "-A"); g("commit", "-q", "-m", "c2"); c2 = g("rev-parse", "HEAD")
        pathlib.Path(root, "x.txt").write_text("3\n")
        g("add", "-A"); g("commit", "-q", "-m", "c3"); c3 = g("rev-parse", "HEAD")
        pathlib.Path(root, "x.txt").write_text("4\n")
        g("add", "-A"); g("commit", "-q", "-m", "c4"); c4 = g("rev-parse", "HEAD")
        g("checkout", "-q", "-b", "side", c1)
        pathlib.Path(root, "y.txt").write_text("side\n")
        g("add", "-A"); g("commit", "-q", "-m", "side"); side = g("rev-parse", "HEAD")
        g("checkout", "-q", "main")

        # Base state: pins point at c2 (as main would after c2's deploy).
        write_pins(c2[:8]); g("add", "-A"); g("commit", "-q", "-m", "pins at c2"); base = g("rev-parse", "HEAD")

        def pr(new_a: str, new_b: str = "cafe0001", msg: str = "deploy", **kw) -> None:
            g("checkout", "-q", "-B", "pr", base)
            write_pins(new_a, new_b, **kw); g("add", "-A"); g("commit", "-q", "-m", msg)

        no_labels: Callable[[str, str], set[str] | None] = lambda _r, _n: set()
        with_label: Callable[[str, str], set[str] | None] = lambda _r, _n: {REVERT_LABEL}
        unreadable: Callable[[str, str], set[str] | None] = lambda _r, _n: None

        def live_from(ref: str) -> Callable[[str], dict[str, tuple[str, str, str]] | None]:
            return lambda path: full_pins_at(root, ref, path)

        def gate(**kw) -> int:
            # Live main is the local `main` branch; the PR branch is cut from `base` (main's tip at cut time).
            args = dict(root=root, base=base, repo="o/r", number="7", head_ref="chore/x", event="pull_request",
                        labels_of=no_labels, live_pins=live_from("main"), live_tree=lambda: tree_pins(root, "main"),
                        fetch_pr=lambda _r, _n: None,
                        fetch_record=lambda _r, _s: "", live_main_sha=g("rev-parse", "main"))
            args.update(kw)
            return run_gate(**args)

        pr(c3[:8]);   check("forward pin (c2 -> c3) passes", gate() == 0)
        with manifest.open("ab") as generated:
            generated.write(b"\n# generated binary payload\n\xff\xf0\xfebinary\n")
        g("add", "-A"); g("commit", "-q", "--amend", "--no-edit")
        try:
            binary_rc = gate()
        except UnicodeDecodeError:
            binary_rc = -1
        check("non-UTF8 generated manifest does not hide a forward pin", binary_rc == 0)
        for payload, label in ((b"\xff\xf0\xfebinary\n", "non-UTF8"), (b"\xff\x00binary\n", "BINARY/NUL")):
            pr(c1[:8])
            with manifest.open("ab") as generated:
                generated.write(b"\n# generated binary payload\n" + payload)
            g("add", "-A"); g("commit", "-q", "--amend", "--no-edit")
            check(f"{label} generated manifest does not hide a downgrade", gate() == 1)
        # THE #14579 SHAPE: forward against the merge-base, backward against live main. Main moved to c4
        # after the PR was cut; the PR still pins c3. Against `base` that is forward; against main, a downgrade.
        g("checkout", "-q", "main"); write_pins(c4[:8]); g("add", "-A"); g("commit", "-q", "-m", "pins at c4 (newer deploy landed)")
        pr(c3[:8]);   check("forward vs merge-base but BEHIND live main (#14579 shape) fails", gate() == 1)
        check("...and the same diff judged against the merge-base alone would pass (the blind spot, kept measurable)",
              gate(live_pins=live_from(base)) == 0)
        pr(c4[:8]);   check("pin equal to live main passes", gate() == 0)
        pr(c2[:8], "cafe0002"); check("svc-a untouched (equals merge-base) is ignored even though main moved; svc-b unknown fails",
                                      gate(ancestry=lambda o, n: UNKNOWN) == 1)
        pr(c4[:8]);   check("live main unreadable -> UNKNOWN, fails closed", gate(live_pins=lambda _p: None, live_tree=lambda: None) == 1)
        g("checkout", "-q", "main"); g("reset", "-q", "--hard", base)   # main back at c2 pins for the remaining cases
        pr(c1[:8]);   check("DOWNGRADE (c2 -> c1) fails", gate() == 1)
        pr(side[:8]); check("DIVERGED (c2 -> side) fails", gate() == 1)
        # A first-deploy placeholder has no source commit to order. Only its exact full pin, evidenced
        # on live main, may be replaced by a source commit that is itself on live main.
        g("checkout", "-q", "main")
        placeholder_ref = "registry.example/openbank-svc-a:sandbox-ac656ace"
        write_pins(c2[:8], raw_a=f"      image: {placeholder_ref}\n")
        g("add", "-A"); g("commit", "-q", "-m", "first-deploy placeholder")
        placeholder = ("ac656ace", "", "registry.example/openbank-svc-a")
        allowlist = pathlib.Path(root, FIRST_DEPLOY_PLACEHOLDERS)
        allowlist.parent.mkdir(parents=True, exist_ok=True)
        allowlist.write_text("# exact production allowlist shape: a bare image reference\n" + placeholder_ref + "\n")
        g("add", "-A"); g("commit", "-q", "-m", "first-deploy placeholder evidence")
        check("placeholder parser reads a bare image reference from the live-main allowlist",
              placeholder_pins_at(root, "main") == {placeholder}, str(placeholder_pins_at(root, "main")))
        pr(c3[:8]); check("evidenced first-deploy placeholder advances to a commit on live main", gate() == 0)
        pr(side[:8]); check("evidenced placeholder still rejects a source divergent from live main", gate() == 1)
        altered_placeholder = ("ac656ace", "@sha256:" + "1" * 64, "registry.example/openbank-svc-a")
        pr(c3[:8]); check("an allowlist entry does not cover a different old digest",
                           gate(live_placeholders=lambda: {altered_placeholder}) == 1)
        pr(c3[:8]); check("an unevidenced first-deploy placeholder remains blocked",
                           gate(live_placeholders=lambda: set()) == 1)
        pr(c3[:8]); check("an unreadable live main does not admit an evidenced placeholder",
                           gate(live_placeholders=lambda: {placeholder}, live_main_sha="") == 1)
        check("an unreadable placeholder allowlist fails closed", placeholder_pins_at(root, base) is None)
        g("checkout", "-q", "main"); g("reset", "-q", "--hard", base)
        pr(c2[:12]);  check("same commit, longer abbreviation, is not a move", gate() == 0)
        # BYPASS 2a: same sha, different digest — a different image under an unchanged source sha.
        pr(c2[:8], digest="1" * 64); check("digest-only change fails closed", gate() == 1)
        # BYPASS 2b: a changed sandbox image line the pin regex cannot parse is skipped, not judged.
        pr(c1[:8], raw_a="      image: registry.example/openbank-svc-a:sandbox-" + c1[:8] + "-evil\n")
        check("unparseable changed sandbox image line fails closed", gate() == 1)
        # Review findings on the first fix: other key syntaxes, registry swap, last-writer-wins, dropped pin.
        pr(c1[:8], raw_a=f"      image: registry.example/openbank-svc-a:sandbox-{c3[:8]}@sha256:{'0' * 64}\n    - name: svc-a-sidecar\n" + '      "image": "registry.example/openbank-svc-a:sandbox-' + c1[:8] + '"\n')
        check("sandbox pin in another key syntax (quoted key) fails closed", gate() == 1)
        pr(c1[:8], raw_a=f"      image: registry.example/openbank-svc-a:sandbox-{c3[:8]}@sha256:{'0' * 64}\n    - name: svc-a-sidecar\n" + "      newTag: sandbox-" + c1[:8] + "\n")
        check("sandbox pin under a kustomize newTag key fails closed", gate() == 1)
        pr(c2[:8], raw_a=f"      image: evil.example/openbank-svc-a:sandbox-{c2[:8]}@sha256:{'0' * 64}\n")
        check("same sha and digest from ANOTHER registry fails closed (repinned)", gate() == 1)
        pr(c2[:8], raw_a=(f"      image: registry.example/openbank-svc-a:sandbox-{c1[:8]}@sha256:{'0' * 64}\n"
                          f"    - name: svc-a2\n      image: registry.example/openbank-svc-a:sandbox-{c2[:8]}@sha256:{'0' * 64}\n"))
        check("a downgrade line hidden by a later line pinning the same name (last-writer-wins) fails", gate() == 1)
        pr(c2[:8], raw_a=(f"      image: registry.example/openbank-svc-a:sandbox-{c3[:8]}@sha256:{'0' * 64}\n"
                          f"    - name: svc-a2\n      image: registry.example/openbank-svc-a:sandbox-{c4[:8]}@sha256:{'0' * 64}\n"))
        check("one name pinned to two DIFFERENT values in one manifest fails closed, even if both are forward", gate() == 1)
        pr(c2[:8], raw_a="      name: svc-a-without-image\n")
        check("a sandbox pin dropped from a manifest that still exists fails closed", gate() == 1)
        pr(c3[:8], raw_a=f"      # was sandbox-{c1[:8]}\n      image: registry.example/openbank-svc-a:sandbox-{c3[:8]}@sha256:{'0' * 64}\n")
        check("a comment mentioning sandbox- next to a forward pin still passes", gate() == 0)
        pr(c2[:8], raw_a=f"      image: registry.example/openbank-svc-a:sandbox-{c2[:8]}@sha256:{'0' * 64}\n"
                          "      destinationPath: s3://openbank-sandbox-db-backups/x\n")
        check("a non-pin line containing `sandbox-` (bucket name) is not a pin", gate() == 0)
        # Review round 3: restating the merge-base pin rewinds a newer live pin; moved/new/deleted manifests.
        g("checkout", "-q", "main"); write_pins(c4[:8]); g("add", "-A"); g("commit", "-q", "-m", "main moves to c4")
        pr(c2[:8], raw_a=f"      image:   registry.example/openbank-svc-a:sandbox-{c2[:8]}@sha256:{'0' * 64}\n")
        check("an added line restating the MERGE-BASE pin while live main is newer fails", gate() == 1)
        g("checkout", "-q", "-B", "pr", base); manifest.unlink()
        moved = pathlib.Path(root, PIN_ROOT, "components/svc-a2/svc-a.yaml"); moved.parent.mkdir(parents=True, exist_ok=True)
        moved.write_text(f"      image: registry.example/openbank-svc-a:sandbox-{c3[:8]}@sha256:{'0' * 64}\n")
        g("add", "-A"); g("commit", "-q", "-m", "move")
        check("a pin MOVED to a new manifest is judged against live main tree-wide (c4 -> c3 fails)", gate() == 1)
        g("checkout", "-q", "-B", "pr", base); moved.parent.mkdir(parents=True, exist_ok=True)
        moved.write_text(f"      image: registry.example/openbank-svc-a:sandbox-{c3[:8]}@sha256:{'0' * 64}\n")
        g("add", "-A"); g("commit", "-q", "-m", "second manifest")
        check("a pin ADDED in a new manifest for an image live main pins elsewhere is judged tree-wide", gate() == 1)
        moved.write_text(f"      image: registry.example/openbank-svc-a:sandbox-{c4[:8]}@sha256:{'0' * 64}\n")
        g("add", "-A"); g("commit", "-q", "-m", "second manifest at live")
        check("...and the same new manifest at live main's pin passes", gate() == 0)
        g("checkout", "-q", "-B", "pr", base); manifest.unlink(); g("add", "-A"); g("commit", "-q", "-m", "decommission svc-a")
        check("deleting a manifest whose image is gone from the whole tree (decommission) passes", gate() == 0)
        g("checkout", "-q", "main"); g("reset", "-q", "--hard", base)
        pr(c2[:8], raw_a=f"      image: registry.example/openbank-svc-a:sandbox-{c2[:8]}@sha256:{'0' * 64}\n"
                          f"      tag: sandbox-{c1[:8].upper()}\n")
        check("an upper-case sandbox tag the pin regex refuses fails closed", gate() == 1)
        pr(c2[:8], "cafe0002"); check("svc-b moves to an unresolvable sha: UNKNOWN fails closed (no API)",
                                      gate(ancestry=lambda o, n: UNKNOWN) == 1)
        pr(c1[:8]);   check("downgrade with the revert label passes", gate(labels_of=with_label) == 0)
        pr(c1[:8]);   check("downgrade with unreadable labels fails (treated as unlabelled)", gate(labels_of=unreadable) == 1)
        pr(c1[:8]);   check("downgrade with no PR number fails", gate(number="") == 1)
        # Carrier: only a VERIFIED carrier (App bot PR, train's own commits, App record of the tree) is
        # judged by its members' labels; anything else on a train/ head is judged on its own labels.
        member_only: Callable[[str, str], set[str] | None] = lambda _r, n: {REVERT_LABEL} if n == "41" else set()
        own_only: Callable[[str, str], set[str] | None] = lambda _r, n: {REVERT_LABEL} if n == "500" else set()

        def carrier_pr(head: str) -> dict:
            return {"user": {"login": carrier_lib.BOT_LOGIN, "type": "Bot", "id": carrier_lib.BOT_ID},
                    "head": {"ref": "train/1-1", "sha": head, "repo": {"full_name": "o/r"}},
                    "labels": [{"name": carrier_lib.CARRIER_LABEL}]}

        def as_carrier(**kw) -> int:
            head = g("rev-parse", "HEAD")
            args = {"head_ref": "train/1-1", "number": "500", "fetch_pr": lambda _r, _n: carrier_pr(head),
                    "fetch_record": lambda _r, _s: g("rev-parse", "HEAD^{tree}")}
            args.update(kw)
            return gate(**args)

        pr(c1[:8], msg="merge-train: member #41\n\nPR-Number: #41\nPR-Head: " + "a" * 40)
        check("verified carrier downgrade, member labelled, passes", as_carrier(labels_of=member_only) == 0)
        check("verified carrier downgrade, member unlabelled, fails", as_carrier(labels_of=no_labels) == 1)
        # BYPASS 1 (forged carrier): a human PR on a train/ head forges a member trailer naming a labelled PR.
        # Neither the branch name nor a commit message proves a carrier; the PR's OWN labels must decide.
        check("FORGED carrier (unverified train/ head, trailer names a labelled PR) fails on its own labels",
              gate(head_ref="train/1-1", number="7", labels_of=member_only) == 1)
        check("bot-authored carrier whose head has NO App record of its tree fails on its own labels",
              as_carrier(labels_of=member_only, fetch_record=lambda _r, _s: "") == 1)
        check("carrier record naming ANOTHER tree fails on its own labels",
              as_carrier(labels_of=member_only, fetch_record=lambda _r, _s: "f" * 40) == 1)
        check("unverified train/ head that IS itself labelled passes on its own label",
              gate(head_ref="train/1-1", number="500", labels_of=own_only) == 0)
        pr(c1[:8], msg="no trailer")
        check("carrier with a foreign commit is not verified; member labels ignored",
              as_carrier(labels_of=member_only) == 1)
        # API fallback mapping, without network.
        for status, want in (("ahead", OK), ("identical", OK), ("behind", DOWNGRADE), ("diverged", DIVERGED), ("garbage", UNKNOWN)):
            fake = subprocess.CompletedProcess([], 0, stdout=status + "\n", stderr="")
            real_run = subprocess.run
            subprocess.run = lambda *a, _f=fake, **k: _f  # type: ignore[assignment]
            try:
                check(f"compare API status {status!r} -> {want}", ancestry_api("o/r", "a" * 8, "b" * 8) == want)
            finally:
                subprocess.run = real_run
        failed = subprocess.CompletedProcess([], 1, stdout="", stderr="HTTP 404")
        real_run = subprocess.run
        subprocess.run = lambda *a, **k: failed  # type: ignore[assignment]
        try:
            check("compare API error -> UNKNOWN", ancestry_api("o/r", "a" * 8, "b" * 8) == UNKNOWN)
        finally:
            subprocess.run = real_run
        quota = subprocess.CompletedProcess([], 1, stdout="", stderr="gh: API rate limit exceeded for installation.")
        with patch.object(subprocess, "run", return_value=quota):
            check("compare installation quota is distinguished from a generic API error",
                  ancestry_api("o/r", "a" * 8, "b" * 8) == ANCESTRY_UNAVAILABLE)
        with patch.object(subprocess, "run", side_effect=subprocess.TimeoutExpired("gh", 60)):
            check("compare timeout is proven unavailable",
                  ancestry_api("o/r", "a" * 8, "b" * 8) == ANCESTRY_UNAVAILABLE)
        # #16696: a FORWARD move judged in a SHALLOW checkout. Both commits are present as objects, but
        # the path between them crosses the shallow boundary, so `--is-ancestor` says no both ways.
        g("config", "uploadpack.allowAnySHA1InWant", "true")
        shallow = os.path.join(root, "shallow")
        subprocess.run(["git", "clone", "-q", "--depth=1", "--branch", "main", f"file://{root}", shallow],
                       check=True, capture_output=True, env=env)
        for sha in (c2, c3, c1):
            subprocess.run(["git", "-C", shallow, "fetch", "-q", "--depth=1", "origin", sha], check=True,
                           capture_output=True, env=env)
        check("shallow fixture really is shallow, with c2/c3 present but disconnected",
              is_shallow(shallow) and git(shallow, "merge-base", "--is-ancestor", c2, c3, check=False).returncode != 0)
        check("full history still answers locally: forward OK", ancestry_local(root, c2, c3) == OK)
        check("full history: true backward is DOWNGRADE", ancestry_local(root, c3, c1) == DOWNGRADE)
        check("full history: true divergence is DIVERGED", ancestry_local(root, c2, side) == DIVERGED)
        check("shallow, unproven ancestry is NOT reported as DIVERGED locally", ancestry_local(shallow, c2, c3) is None,
              str(ancestry_local(shallow, c2, c3)))
        # #20654, #20656: gates of one shard share a checkout, and deploy-pin-branch-contract unshallows it.
        # When that lands after a negative ancestry answer but before the completeness check, the "no" of a
        # cut history used to be confirmed by the now complete one: a forward move reported as DIVERGED.
        # Real git, history completed right before the Nth git call, for every N the check can make; and the
        # opposite race, a complete history cut there by another gate's `fetch --depth=1`.
        subprocess.run(["git", "-C", shallow, "fetch", "-q", "--depth=1", "origin", side], check=True,
                       capture_output=True, env=env)
        real_git = git

        def interfere_before(clone: str, nth: int, calls: list[str], command: tuple[str, ...]) -> Callable:
            """`git`, but another process runs `command` in `clone` right before this process's nth call."""
            def wrapped(where: str, *args: str, check: bool = True) -> subprocess.CompletedProcess:
                calls.append(args[0])
                if len(calls) == nth:
                    subprocess.run(["git", "-C", clone, *command], check=True, capture_output=True, env=env)
                return real_git(where, *args, check=check)
            return wrapped

        full = os.path.join(root, "full")
        subprocess.run(["git", "clone", "-q", f"file://{root}", full], check=True, capture_output=True, env=env)
        check("full fixture is complete", not is_shallow(full))
        unshallow = ("fetch", "-q", "--unshallow", "origin", "main", side)
        for (race, start, command), (label, old, new, truth) in itertools.product(
                (("completed", shallow, unshallow), ("cut", full, None)),
                (("forward", c2, c3, OK), ("rollback", c3, c1, DOWNGRADE), ("divergence", c2, side, DIVERGED))):
            # A cut must hit the commit whose ancestry the answer walks: the newer one of a linear pair.
            command = command or ("fetch", "-q", "--depth=1", "origin", old if label == "rollback" else new)
            proven = 0
            for nth in range(1, 13):
                clone = os.path.join(root, f"race-{race}-{label}-{nth}")
                shutil.copytree(start, clone, symlinks=True)
                calls: list[str] = []
                with patch.dict(globals(), {"git": interfere_before(clone, nth, calls, command)}):
                    seen = ancestry_local(clone, old, new)
                # None = "not proven here", which the compare API then decides; any other answer must be true.
                check(f"history {race} before git call {nth}: {label} is never misjudged", seen in (truth, None),
                      f"{seen} after {calls}")
                proven += seen == truth
                shutil.rmtree(clone)
                if len(calls) < nth:
                    break   # the check ended before call nth: every interleaving has been tried
            else:
                check(f"every interleaving of the {race} {label} case was tried", False, "more git calls than expected")
            check(f"{label}: a history {race} during the check still gives a proven answer", proven > 0)

        # The same race through the whole gate: exit 0 for the forward move, 1 for the real rollback, and 1
        # with NOT_EVALUATED when the history cannot be completed and the compare API does not answer.
        for label, new, completes, want_rc, want_text in (
                ("forward move", c3, True, 0, "all forward"),
                ("rollback", c1, True, 1, "is DOWNGRADE"),
                ("history that cannot be completed", c3, False, 1, "NOT_EVALUATED")):
            pr(new[:8])
            clone = os.path.join(root, "race-gate")
            subprocess.run(["git", "clone", "-q", "--depth=2", "--branch", "pr", f"file://{root}", clone],
                           check=True, capture_output=True, env=env)
            for sha in (c1, c2, c3):
                subprocess.run(["git", "-C", clone, "fetch", "-q", "--depth=1", "origin", sha], check=True,
                               capture_output=True, env=env)
            done: list[str] = []
            asked: list[str] = []

            def racing(where: str, *args: str, check: bool = True, clone: str = clone,
                       completes: bool = completes, done: list[str] = done, asked: list[str] = asked) -> subprocess.CompletedProcess:
                # Complete the history between the last negative ancestry answer and the next completeness check.
                if completes and not done and args[0] == "rev-parse" and "--is-shallow-repository" in args and asked:
                    subprocess.run(["git", "-C", clone, "fetch", "-q", "--unshallow", "origin", "main"],
                                   check=True, capture_output=True, env=env)
                    done.append("completed")
                if args[0] == "merge-base":
                    asked.append(args[2])
                return real_git(where, *args, check=check)

            buf = io.StringIO()
            with patch.dict(globals(), {"git": racing, "ancestry_api": lambda _r, _o, _n: UNKNOWN,
                                        "hydrate_main_history": lambda *_a: False}), contextlib.redirect_stdout(buf):
                rc = gate(root=clone, live_pins=lambda path, clone=clone: full_pins_at(clone, base, path),
                          live_tree=lambda clone=clone: tree_pins(clone, base), live_main_sha=base)
            check(f"whole gate, {label}: rc {want_rc}", rc == want_rc and want_text in buf.getvalue()
                  and "is DIVERGED" not in buf.getvalue(), f"rc={rc} {buf.getvalue()}")
            check(f"whole gate, {label}: the race really was staged", bool(done) == completes)
            shutil.rmtree(clone)

        api_calls: list[tuple[str, str]] = []

        def api_says(status: str) -> Callable[[str, str, str], str]:
            def f(_repo: str, o: str, n: str) -> str:
                api_calls.append((o, n))
                return status
            return f
        check("shallow forward move resolved by the compare API passes (OK)",
              resolve_ancestry(shallow, "o/r", c2, c3, api=api_says(OK)) == OK and api_calls == [(c2, c3)])
        check("shallow true backward via API stays DOWNGRADE",
              resolve_ancestry(shallow, "o/r", c3, c1, api=api_says(DOWNGRADE)) == DOWNGRADE)
        check("shallow, API cannot answer -> UNKNOWN (never DIVERGED, never OK)",
              resolve_ancestry(shallow, "o/r", c2, c3, api=api_says(UNKNOWN)) == UNKNOWN)
        api_calls.clear()
        check("full history never consults the API", resolve_ancestry(root, "o/r", c2, c3, api=api_says(UNKNOWN)) == OK
              and api_calls == [])

        fetch_head = pathlib.Path(shallow, ".git", "FETCH_HEAD")
        original_fetch_head = fetch_head.read_bytes()
        original_main = git(shallow, "rev-parse", "origin/main").stdout.strip()
        api_calls.clear()

        def hydrate_fixture() -> bool:
            return bounded_fetch(
                ["git", "-C", shallow, "fetch", "--quiet", "--no-write-fetch-head",
                 "--refmap=", "--deepen=8", "origin", c3],
                git_environment(),
            )

        check("failed bounded fetch falls back without a positive verdict",
              resolve_ancestry(shallow, "o/r", c2, c3, api=api_says(UNKNOWN),
                               hydrate=lambda: False) == UNKNOWN and api_calls == [(c2, c3)])
        api_calls.clear()
        check("real shallow history fetch proves the forward move locally",
              resolve_ancestry(shallow, "o/r", c2, c3, api=api_says(UNKNOWN),
                               hydrate=hydrate_fixture) == OK and not api_calls)
        check("bounded fetch preserves pinned refs",
              fetch_head.read_bytes() == original_fetch_head
              and git(shallow, "rev-parse", "origin/main").stdout.strip() == original_main)

        with patch.dict(os.environ, {"GITHUB_REPOSITORY": "Example/Repo"}), \
             patch.dict(globals(), {"bounded_fetch": Mock()}) as patched:
            check("file origin and non-top-level root never invoke hydration",
                  not hydrate_main_history(shallow, "Example/Repo", c3)
                  and not hydrate_main_history(os.path.join(shallow, ".git"), "Example/Repo", c3)
                  and not patched["bounded_fetch"].called)

        process = Mock(pid=12345)
        process.wait.side_effect = [subprocess.TimeoutExpired("fixture", 1), -9]
        manager = Mock()
        manager.__enter__ = Mock(return_value=process)
        manager.__exit__ = Mock(return_value=False)
        with patch.object(subprocess, "Popen", return_value=manager) as spawn, \
             patch.object(os, "killpg") as kill:
            check("timeout kills and waits for the owned process group",
                  not bounded_fetch(["git"], git_environment(), timeout=1)
                  and spawn.call_args.kwargs["start_new_session"]
                  and kill.call_args.args == (process.pid, signal.SIGKILL)
                  and process.wait.call_count == 2)

        hydrate_once = Mock(return_value=False)
        compare = Mock(return_value=UNKNOWN)

        def judge_fixture(_root, _base, decide, _live_pins, _live_tree, _first_deploy):
            check("both unresolved pin decisions remain UNKNOWN",
                  decide(c1, c2) == UNKNOWN and decide(c2, c3) == UNKNOWN)
            return []

        with patch.dict(globals(), {
            "live_ref": Mock(return_value=c3),
            "ancestry_local": Mock(return_value=None),
            "is_shallow": Mock(return_value=True),
            "hydrate_main_history": hydrate_once,
            "ancestry_api": compare,
            "judge": judge_fixture,
        }), contextlib.redirect_stdout(io.StringIO()):
            run_gate(shallow, c3, "o/r", "1", "fixture", "pull_request")
        check("run_gate hydrates at most once and independently falls back per pair",
              hydrate_once.call_count == 1 and compare.call_count == 2)


        # The unresolvable case is reported as NOT_EVALUATED, distinct from DIVERGED, and still fails.
        pr(c3[:8])
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = gate(ancestry=lambda o, n: UNKNOWN)
        out = buf.getvalue()
        check("unresolvable ancestry fails closed with a distinct NOT_EVALUATED error",
              rc == 1 and "NOT_EVALUATED" in out and "DIVERGED" not in out
              and "GATE_VERDICT=" not in out, out)
        for second_verdict, typed in ((ANCESTRY_UNAVAILABLE, True), (DOWNGRADE, False), (UNKNOWN, False)):
            pr(c3[:8], "cafe0002")
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = gate(ancestry=lambda _o, n, fallback=second_verdict: ANCESTRY_UNAVAILABLE if n == c3[:8] else fallback)
            out = buf.getvalue()
            check(f"ancestry unavailable alongside {second_verdict} fails with typed verdict={typed}",
                  rc == 1 and ("GATE_VERDICT=NOT_EVALUATED" in out) == typed, out)
        # Push to main: no base, counts subjects, exits 0; PR without base: exit 2.
        pr(c3[:8]);   check("push with no base exits 0", gate(base="", event="push") == 0)
        check("pull_request with no base exits 2", gate(base="") == 2)
        check("subjects are counted from the tree", count_subjects(root) == 2)
        baseline = pathlib.Path(root, EXTERNAL_SOURCE_BASELINE)
        baseline.parent.mkdir(parents=True, exist_ok=True)
        baseline.write_text("openbank-pricing-service\n", encoding="utf-8")
        check("an external-source image may rebase off a sha this repo cannot resolve",
              external_source_rebase(root, "openbank-pricing-service",
                                     ("09ed6fc", "@sha256:" + "a" * 64, "registry.example/openbank-pricing-service"),
                                     (c3[:8], "@sha256:" + "b" * 64, "registry.example/openbank-pricing-service")))
        check("the same unresolvable old sha on a same-repo image stays refused",
              not external_source_rebase(root, "openbank-svc-a",
                                         ("09ed6fc", "", "registry.example/openbank-svc-a"),
                                         (c3[:8], "", "registry.example/openbank-svc-a")))
        check("an external-source rebase onto a sha this repo also cannot resolve stays refused",
              not external_source_rebase(root, "openbank-pricing-service",
                                         ("09ed6fc", "", "registry.example/openbank-pricing-service"),
                                         ("fffffff", "", "registry.example/openbank-pricing-service")))
        baseline.unlink()
        # Pin parser: the real line shapes.
        text = ("          image: 123456789012.dkr.ecr.eu-north-1.amazonaws.com/openbank-admin-ui:sandbox-2d089f8fe-run41159167054\n"
                "          image: 123456789012.dkr.ecr.eu-north-1.amazonaws.com/openbank-aml-service:sandbox-48a6da90@sha256:" + "e" * 64 + "\n"
                "          image: ghcr.io/x/y:1.2.3\n")
        check("parser reads -run and @sha256 shapes and ignores non-sandbox images",
              pins_in_text(text) == {"openbank-admin-ui": "2d089f8fe", "openbank-aml-service": "48a6da90"}, str(pins_in_text(text)))

    for f in fails:
        print(f"FAIL {f}")
    print(f"self-test: {len(fails)} failure(s)")
    return 1 if fails else 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    ap.add_argument("--root", default=".")
    ap.add_argument("--base", default=os.environ.get("PR_DIFF_BASE", ""))
    ap.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "JiRaska/open-bank-oss"))
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    return run_gate(root=a.root, base=a.base, repo=a.repo, number=os.environ.get("PR_NUMBER", ""),
                    head_ref=os.environ.get("GITHUB_HEAD_REF", ""), event=os.environ.get("GITHUB_EVENT_NAME", ""))


if __name__ == "__main__":
    sys.exit(main())
