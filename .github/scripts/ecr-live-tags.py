#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Tag every deployed openbank-* image `live-<digest12>` so ECR lifecycle never expires it (#14189).

The service lifecycle policy (ecr-lifecycle-policies.tf) keeps the newest N `sandbox-*` builds
and does not know what is deployed: a build ranked beyond N expires while pods still run it, and
the outage surfaces only at the next pull (ImagePullBackOff). Its priority-1 rule never expires
an image carrying a `live-` tag, and ECR does not let a lower-priority rule expire an image a
higher-priority rule matched. This script owns that tag:

  protected = every openbank-* image referenced by gitops or the ARC runner pin at HEAD, plus
              every one referenced on main within the last WINDOW_DAYS (rollback targets and a
              Rollout's previous stable revision), plus every digest in PROTECTED_FILE, for images
              that run or serve as a rollback target although no manifest on main names them
  tag       = put-image of the SAME manifest under `live-<first 12 hex of digest>` (idempotent;
              works for digest pins whose tag has moved, e.g. keycloak / ci-runner)
  untag     = remove `live-*` tags whose digest is no longer protected

`live-<digest12>` rather than one moving tag per repository: several digests per repository must
be protected at once (Rollout stable + canary, rollback history), and a name derived from the
digest is stable under IMMUTABLE_WITH_EXCLUSION, where a moving tag could never be re-pointed.

Fails closed: if any HEAD reference cannot be resolved to a digest, nothing is untagged. A
malformed line in PROTECTED_FILE stops the run before it changes anything. A listed image that is
not in ECR, or an entry past its end date, fails the run after the tags are written; an ended entry
keeps its protection until someone removes the line, because the image may still be running.
`--dry-run` prints the plan; `--selftest` exercises the pure parts against known cases.
"""
from __future__ import annotations

import argparse
import datetime
import json
import re
import subprocess
import sys

WINDOW_DAYS = 14
# A first-registration placeholder pin (fleet-attestation-placeholders.txt) legitimately names an
# image that is absent from ECR until the first deploy builds it. The REPOSITORY, though, is
# created by the platform OpenTofu apply (ecr-service-repositories.tf derives it from the very
# pin), and CI cannot create it. Past this grace the missing repository is a stuck owner step,
# not a deploy in flight: fetch-broker sat 9 days with its Argo app Degraded and every 3-hourly
# auto-deploy reconcile failing at "docker push", and the only red was a job nobody was watching.
PLACEHOLDER_GRACE_DAYS = 3.0
PLACEHOLDER_FILE = ".github/scripts/fleet-attestation-placeholders.txt"
PROTECTED_FILE = ".github/scripts/ecr-protected-images.txt"
LIVE_PREFIX = "live-"
SCAN_PATHS = ["openbank-infra/gitops", "openbank-infra/aws/envs/sandbox-platform/arc-runners.tf"]

# The repository, then an optional :tag, then an optional @digest. The host may be literal or a
# Terraform interpolation (arc-runners.tf), so anchor on the `/openbank-` path segment instead.
REF_RE = re.compile(
    r"(?:amazonaws\.com|\})/(openbank-[a-z0-9-]+)(?::([A-Za-z0-9][A-Za-z0-9._-]{0,127}))?(?:@(sha256:[0-9a-f]{64}))?"
)
MANIFEST_TYPES = [
    "application/vnd.oci.image.index.v1+json",
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.list.v2+json",
    "application/vnd.docker.distribution.manifest.v2+json",
]


def parse_refs(text: str) -> set[tuple[str, str | None, str | None]]:
    """(repository, tag, digest) for every pinned reference; bare `repo:` mentions are skipped."""
    out = set()
    for repo, tag, digest in REF_RE.findall(text):
        if tag or digest:
            out.add((repo, tag or None, digest or None))
    return out


def parse_protected(text: str) -> dict[tuple[str, str], datetime.date]:
    """(repository, digest) -> last day, from `repository digest YYYY-MM-DD reason` lines.

    Every line that is neither blank nor a comment must be a complete entry: all problems are
    collected and raised together, so no line is ever skipped.
    """
    out: dict[tuple[str, str], datetime.date] = {}
    problems = []
    for n, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        fields = line.split(None, 3)
        if len(fields) < 4:
            problems.append(f"line {n}: needs repository, digest, end date and reason")
            continue
        repo, digest, until, _reason = fields
        day = None
        if not re.fullmatch(r"openbank-[a-z0-9-]+", repo):
            problems.append(f"line {n}: not an openbank-* repository: {repo}")
        if not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
            problems.append(f"line {n}: not a full sha256 digest: {digest}")
        if re.fullmatch(r"\d{4}-\d{2}-\d{2}", until):
            try:
                day = datetime.date.fromisoformat(until)
            except ValueError:
                pass
        if day is None:
            problems.append(f"line {n}: not a YYYY-MM-DD date: {until}")
        if (repo, digest) in out:
            problems.append(f"line {n}: duplicate entry for {repo} {digest}")
        out[(repo, digest)] = day
    if problems:
        raise ValueError("; ".join(problems))
    return out


def protected_errors(entries, tags_by_repo, today: datetime.date) -> list[str]:
    """Entries a human must act on: the image is gone, or the end date has passed."""
    errors = []
    for (repo, digest), until in sorted(entries.items()):
        if digest not in tags_by_repo.get(repo, {}).values():
            errors.append(f"{PROTECTED_FILE}: {repo} {digest} is not a tagged image in ECR, so it is not protected")
        elif today > until:
            errors.append(f"{PROTECTED_FILE}: {repo} {digest} ended on {until}; it stays protected until the "
                          f"line is removed or its date is extended")
    return errors


def live_tag(digest: str) -> str:
    return LIVE_PREFIX + digest.split(":", 1)[1][:12]


def plan(protected: dict[str, set[str]], live_now: dict[str, dict[str, str]],
         all_tags: dict[str, dict[str, str]] | None = None):
    """protected: repo -> digests; live_now: repo -> {live tag: digest}. Returns (add, remove).

    A live- tag is removed only when its image carries another tag. BatchDeleteImage deletes an
    image whose LAST tag it removes, so a live-only image (a digest pin whose tag moved) keeps its
    tag rather than being deleted here; it is reported instead.
    """
    all_tags = all_tags if all_tags is not None else live_now
    add, remove = [], []
    for repo, digests in sorted(protected.items()):
        have = set(live_now.get(repo, {}).values())
        for d in sorted(digests - have):
            add.append((repo, d))
    for repo, tags in sorted(live_now.items()):
        keep = protected.get(repo, set())
        for t, d in sorted(tags.items()):
            others = [x for x, xd in all_tags.get(repo, {}).items() if xd == d and x != t]
            if d not in keep and others:
                remove.append((repo, t))
    return add, remove


def sh(*args: str) -> str:
    return subprocess.run(args, check=True, capture_output=True, text=True).stdout


def aws(*args: str) -> dict:
    return json.loads(sh("aws", "ecr", *args, "--output", "json") or "{}")


def refs_in_window(days: int = WINDOW_DAYS) -> set[tuple[str, str | None, str | None]]:
    refs = set()
    for path in SCAN_PATHS:
        refs |= parse_refs(sh("git", "grep", "-h", "-E", "/openbank-", "HEAD", "--", path))
    log = sh("git", "log", f"--since={days}.days", "--first-parent", "-p", "--format=", "HEAD", "--", *SCAN_PATHS)
    refs |= parse_refs("\n".join(l for l in log.splitlines() if l[:1] in "+-"))
    return refs


def head_refs() -> set[tuple[str, str | None, str | None]]:
    refs = set()
    for path in SCAN_PATHS:
        refs |= parse_refs(sh("git", "grep", "-h", "-E", "/openbank-", "HEAD", "--", path))
    return refs


def list_tags(repo: str) -> dict[str, str]:
    """tag -> digest for every tagged image in one repository (one paginated listing)."""
    imgs = aws("describe-images", "--repository-name", repo, "--filter", "tagStatus=TAGGED")["imageDetails"]
    return {t: i["imageDigest"] for i in imgs for t in i.get("imageTags", [])}


def collect_tags(existing, lister) -> dict[str, dict[str, str]]:
    """Tags for EVERY existing repository, referenced or not.

    live- tags in a repository nothing references any more must still be seen to be removed, so
    an unreferenced repository is listed like any other, never given an empty tag map.
    """
    return {repo: lister(repo) for repo in sorted(existing)}


def resolve(refs, tags_by_repo: dict[str, dict[str, str]]):
    """repo -> digests. A tag that no longer exists (expired, or never pushed) is reported."""
    out: dict[str, set[str]] = {}
    unresolved = []
    for repo, tag, digest in sorted(refs, key=lambda r: tuple(x or "" for x in r)):
        if repo not in tags_by_repo:
            unresolved.append((repo, tag, digest, "no repository"))
            continue
        if not digest:
            digest = tags_by_repo[repo].get(tag)
            if not digest:
                unresolved.append((repo, tag, None, "tag not found"))
                continue
        out.setdefault(repo, set()).add(digest)
    return out, unresolved


def missing_repository_errors(unresolved, placeholder_age_days, grace_days=PLACEHOLDER_GRACE_DAYS):
    """Errors for HEAD pins whose ECR repository does not exist.

    unresolved: resolve()'s fourth return. placeholder_age_days: (repo, tag) -> age in days of the
    placeholder-allowlist line naming it. A missing repository is tolerated only for a declared
    placeholder younger than the grace; an undeclared one, or an old one, is an error. A pin whose
    repository EXISTS but whose tag does not is a different state ("tag not found") and is left to
    the existing warning, because it is also what an expired rollback target looks like.
    """
    errors = []
    missing = [u for u in unresolved if u[3] == "no repository"]
    if missing and placeholder_age_days is None:
        # Shallow clone: `git log -S` finds nothing, so every placeholder would read "undeclared"
        # and the run would be red for the wrong reason. Say so instead.
        return [f"placeholder history unavailable (shallow checkout; needs fetch-depth: 0), cannot judge "
                f"{len(missing)} pin(s) with a missing ECR repository: "
                + ", ".join(f"{r}:{t}" for r, t, _d, _x in missing)]
    for repo, tag, _digest, reason in unresolved:
        if reason != "no repository":
            continue
        age = placeholder_age_days.get((repo, tag))
        if age is None:
            errors.append(f"{repo}:{tag} is pinned in gitops, its ECR repository does not exist and the pin is "
                          f"not a declared placeholder")
        elif age > grace_days:
            errors.append(f"{repo}:{tag} has been a first-registration placeholder for {age:.1f} days "
                          f"(grace {grace_days:g}) and its ECR repository still does not exist: the platform "
                          f"OpenTofu apply that creates it is pending")
    return errors


def placeholder_ages(now=None) -> dict[tuple[str, str | None], float] | None:
    """(repo, tag) -> days since the commit that added its placeholder-allowlist line; None if shallow."""
    now = now or datetime.datetime.now(datetime.timezone.utc)
    if sh("git", "rev-parse", "--is-shallow-repository").strip() == "true":
        return None
    ages = {}
    try:
        lines = open(PLACEHOLDER_FILE, encoding="utf-8").read().splitlines()
    except OSError:
        return ages
    for line in lines:
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        for repo, tag, _d in parse_refs(line):
            log = sh("git", "log", "-S" + line, "--format=%cI", "--", PLACEHOLDER_FILE).split()
            if log:  # the line is present now, so the newest commit that changed its count added it;
                # no history leaves the pin undeclared, which is the strict reading
                added = datetime.datetime.fromisoformat(log[0])
                ages[(repo, tag)] = (now - added).total_seconds() / 86400
    return ages


def live_tags(tags_by_repo: dict[str, dict[str, str]]) -> dict[str, dict[str, str]]:
    out = {}
    for repo, tags in tags_by_repo.items():
        live = {t: d for t, d in tags.items() if t.startswith(LIVE_PREFIX)}
        if live:
            out[repo] = live
    return out


def put_live(repo: str, digest: str) -> None:
    img = aws("batch-get-image", "--repository-name", repo, "--image-ids", f"imageDigest={digest}",
              "--accepted-media-types", *MANIFEST_TYPES)["images"][0]
    try:
        sh("aws", "ecr", "put-image", "--repository-name", repo, "--image-tag", live_tag(digest),
           "--image-digest", digest, "--image-manifest", img["imageManifest"],
           "--image-manifest-media-type", img["imageManifestMediaType"])
    except subprocess.CalledProcessError as e:
        if "ImageAlreadyExistsException" not in e.stderr:
            raise


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--selftest", action="store_true")
    a = ap.parse_args()
    if a.selftest:
        return selftest()

    # Read first: a malformed list must stop the run before any tag changes.
    with open(PROTECTED_FILE, encoding="utf-8") as f:
        listed = parse_protected(f.read())
    existing = {r["repositoryName"] for r in aws("describe-repositories")["repositories"]
                if r["repositoryName"].startswith("openbank-")}
    head_r, window_r = head_refs(), refs_in_window()
    tags_by_repo = collect_tags(existing, list_tags)

    head, head_unresolved = resolve(head_r, tags_by_repo)
    protected, _ = resolve(window_r, tags_by_repo)  # history refs may legitimately be gone
    for repo, ds in head.items():
        protected.setdefault(repo, set()).update(ds)
    for repo, digest in listed:
        if digest in tags_by_repo.get(repo, {}).values():  # a missing one is an error below
            protected.setdefault(repo, set()).add(digest)
    list_errors = protected_errors(listed, tags_by_repo, datetime.datetime.now(datetime.timezone.utc).date())
    current = live_tags(tags_by_repo)
    add, remove = plan(protected, current, tags_by_repo)

    for u in head_unresolved:
        print(f"::warning::HEAD reference not resolvable: {u}")
    print(f"protected digests: {sum(len(v) for v in protected.values())} in {len(protected)} repositories, "
          f"{len(listed)} of them listed in {PROTECTED_FILE}")
    for repo, d in add:
        print(f"tag   {repo} {live_tag(d)} -> {d}")
    if head_unresolved:
        # Fail closed: a reference we cannot see might be one we must keep.
        print(f"::warning::{len(head_unresolved)} HEAD reference(s) unresolved — untagging nothing this run")
        remove = []
    for repo, t in remove:
        print(f"untag {repo} {t}")
    if a.dry_run:
        for e in list_errors:
            print(f"::error::{e}")
        return 1 if list_errors else 0
    for repo, d in add:
        put_live(repo, d)
    for repo, t in remove:
        sh("aws", "ecr", "batch-delete-image", "--repository-name", repo, "--image-ids", f"imageTag={t}")
    errors = list_errors + missing_repository_errors(head_unresolved, placeholder_ages())
    for e in errors:
        print(f"::error::{e}")
    return 1 if errors else 0


def selftest_main(good: str, d1: str, d2: str) -> None:
    """main() against a fake registry: what the list changes, and what it refuses to do."""
    import contextlib
    import io
    import os
    import tempfile
    import unittest.mock as mock
    g = globals()

    def go(listing: str, tags: dict[str, str]):
        calls: list[tuple] = []
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "list.txt")
            with open(path, "w", encoding="utf-8") as f:
                f.write(listing)
            fakes = {
                "PROTECTED_FILE": path, "head_refs": set, "refs_in_window": set, "placeholder_ages": dict,
                "aws": lambda *_: {"repositories": [{"repositoryName": "openbank-x"}]},
                "list_tags": lambda _repo: tags, "put_live": lambda r, d: calls.append(("tag", r, d)),
                "sh": lambda *x: calls.append(("untag", x[-1])) or "",
            }
            with mock.patch.dict(g, fakes), mock.patch.object(sys, "argv", ["x"]), \
                    contextlib.redirect_stdout(io.StringIO()):
                try:
                    return main(), calls
                except ValueError:
                    return "stopped", calls
    future, past = good.replace("2027-01-31", "9999-12-31"), good.replace("2027-01-31", "2000-01-01")
    tagged = {"sandbox-1": d1, live_tag(d1): d1}
    assert go(future, {"sandbox-1": d1}) == (0, [("tag", "openbank-x", d1)])
    assert go(future, tagged) == (0, [])
    # Without the entry the same tag is removed, so it is the list that keeps it.
    assert go("", tagged) == (0, [("untag", f"imageTag={live_tag(d1)}")])
    assert go(past, tagged) == (1, [])  # ended: red, still protected
    assert go(future, {"sandbox-2": d2}) == (1, [])  # not in ECR: red
    assert go(future + "broken", {"sandbox-1": d1}) == ("stopped", [])  # malformed: nothing changes


def selftest() -> int:
    d1, d2 = "sha256:" + "a" * 64, "sha256:" + "b" * 64
    text = (
        "image: 123456789012.dkr.ecr.eu-north-1.amazonaws.com/openbank-ledger-service:sandbox-1234abcd\n"
        f"image: 123456789012.dkr.ecr.eu-north-1.amazonaws.com/openbank-keycloak:26.8.0-optimized@{d1}\n"
        f'runner_image = "${{x}}.dkr.ecr.${{y}}.amazonaws.com/openbank-ci-runner@{d2}"\n'
        "pattern: 123456789012.dkr.ecr.eu-north-1.amazonaws.com/openbank-*\n"
    )
    got = parse_refs(text)
    want = {
        ("openbank-ledger-service", "sandbox-1234abcd", None),
        ("openbank-keycloak", "26.8.0-optimized", d1),
        ("openbank-ci-runner", None, d2),
    }
    assert got == want, got
    assert live_tag(d1) == "live-aaaaaaaaaaaa"
    # Known positive: an unprotected live tag is removed, a protected digest is tagged.
    add, remove = plan({"r": {d1}}, {"r": {"live-bbbbbbbbbbbb": d2}}, {"r": {"live-bbbbbbbbbbbb": d2, "sandbox-x": d2}})
    assert add == [("r", d1)] and remove == [("r", "live-bbbbbbbbbbbb")], (add, remove)
    # A live- tag that is its image's only tag is never removed (removal would delete the image).
    assert plan({"r": set()}, {"r": {"live-bbbbbbbbbbbb": d2}}, {"r": {"live-bbbbbbbbbbbb": d2}}) == ([], [])
    # Known negative: already tagged and protected -> nothing to do.
    assert plan({"r": {d1}}, {"r": {live_tag(d1): d1}}) == ([], [])
    # Unreferenced repository: its stale live- tag must be listed and then removed, not hidden.
    fake = {"gone": {"live-bbbbbbbbbbbb": d2, "sandbox-x": d2}, "used": {}}
    tags = collect_tags({"gone", "used"}, lambda r: fake[r])
    assert tags["gone"] == fake["gone"], tags
    _, rm = plan({"used": {d1}}, live_tags(tags), tags)
    assert rm == [("gone", "live-bbbbbbbbbbbb")], rm
    # Missing repository: undeclared -> error; fresh placeholder -> tolerated; stale placeholder -> error;
    # a missing TAG in an existing repository is not this check's business.
    miss = [("openbank-x", "sandbox-1", None, "no repository")]
    assert len(missing_repository_errors(miss, {})) == 1
    assert missing_repository_errors(miss, {("openbank-x", "sandbox-1"): 1.0}) == []
    assert len(missing_repository_errors(miss, {("openbank-x", "sandbox-1"): 9.0})) == 1
    assert missing_repository_errors([("openbank-x", "sandbox-1", None, "tag not found")], {}) == []
    # Shallow checkout: a distinct error, never "undeclared".
    shallow = missing_repository_errors(miss, None)
    assert len(shallow) == 1 and "history unavailable" in shallow[0], shallow
    assert missing_repository_errors([("openbank-x", "sandbox-1", None, "tag not found")], None) == []
    # Protected list: a good line is read, and every way of getting one wrong raises.
    day = datetime.date(2027, 1, 31)
    good = f"# note\n\nopenbank-x {d1} 2027-01-31 runs, not pinned on main\n"
    listed = parse_protected(good)
    assert listed == {("openbank-x", d1): day}, listed
    for bad in (f"openbank-x {d1} 2027-01-31", f"openbank-x {d1[:-1]} 2027-01-31 why",
                f"openbank-x {d1} 2027-02-30 why", f"openbank-x {d1} 20270131 why",
                f"docker-hub/x {d1} 2027-01-31 why", f"openbank-x:tag {d1} 2027-01-31 why",
                f"openbank-x {d1} 2027-01-31 twice", "openbank-x"):
        try:
            parse_protected(good + bad)
        except ValueError as e:
            assert "line 4" in str(e), e
        else:
            raise AssertionError(f"accepted a malformed entry: {bad}")
    here = {"openbank-x": {"sandbox-1": d1}}
    assert protected_errors(listed, here, day) == []  # holds through its last day
    assert "ended on" in protected_errors(listed, here, day + datetime.timedelta(days=1))[0]
    for gone in ({}, {"openbank-x": {"sandbox-2": d2}}):
        assert "not a tagged image" in protected_errors(listed, gone, day)[0]
    selftest_main(good, d1, d2)
    with open(PROTECTED_FILE, encoding="utf-8") as f:
        parse_protected(f.read())  # the committed list itself
    print("SUBJECTS=17")
    print("ecr-live-tags selftest: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
