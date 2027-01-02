#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Report images in use that ECR is about to expire and that nobody else can serve (#14189).

An expired image does not hurt the pod that runs it. It hurts the next node: the pull fails and the
pod stays in ImagePullBackOff. So the question has to be asked before the expiry date.

Input: one `<user of the image><TAB><image reference>` per line, captured from the cluster by the
image-expiry-watch CronJob. For every reference into this account's registry:

  1. read when the image was pushed and the LIVE lifecycle policy of its repository;
  2. take the first rule by priority whose tag selection matches the image (ECR's own semantics: a
     lower-priority rule can never expire it). An age rule gives a date. A count rule gives none,
     so the image's place among the images of that rule is compared with the count: fewer than
     COUNT_MARGIN newer builds left before it expires is a finding. ecr-live-tags.py is what
     protects such an image, from a manifest on main or from ecr-protected-images.txt. That ends
     too, so an image in use is also a finding when its live- tag goes within ENDING_DAYS because main
     stopped naming it, and a list entry is one from ENTRY_WARN_DAYS before its last day;
  3. if the date is within --days, or the image is already gone, ask the upstream registry for the
     same digest when the repository is a pull-through cache. Upstream has it: ECR fetches it again,
     no finding. Upstream does not, or cannot be asked: finding.

Exit 0 = nothing due, 1 = findings, 2 = the check could not do its work. A check that could not look
must never read as "nothing found".

  check-running-image-expiry.py --images FILE [--days 14]
  check-running-image-expiry.py --self-test
  check-running-image-expiry.py --check-wiring
"""
from __future__ import annotations

import argparse
import datetime as dt
import importlib.util
import json
import os
import pathlib
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

REPO = pathlib.Path(__file__).resolve().parents[2]
SCRIPT_REL = ".github/scripts/check-running-image-expiry.py"
CRONJOB = REPO / "openbank-infra/gitops/components/image-expiry-watch/image-expiry-watch.yaml"
APP = REPO / "openbank-infra/gitops/apps/image-expiry-watch.yaml"

REF_RE = re.compile(
    r"^(?:[a-z-]+://)?(?P<account>\d{12})\.dkr\.ecr\.[a-z0-9-]+\.amazonaws\.com/"
    r"(?P<repo>[a-z0-9][a-z0-9._/-]*?)(?::(?P<tag>[A-Za-z0-9_][\w.-]*))?(?:@(?P<digest>sha256:[0-9a-f]{64}))?$"
)
ACCEPT = ", ".join([
    "application/vnd.oci.image.index.v1+json",
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.list.v2+json",
    "application/vnd.docker.distribution.manifest.v2+json",
])

# Workloads whose image is ALREADY missing and that wait for a decision, so that a known case does not
# keep the job red and hide the next one. (workload, repository) -> (last day it holds, reason).
# It covers that workload and repository only, never an image that is still due to expire, and after
# the date the finding fails the job again.
KNOWN_MISSING = {
    ("mcp-synthetic-sandbox/customer-edge-sandbox", "openbank-customer-edge"):
        (dt.date(2027, 1, 31), "environment has placeholder settings; its owner completes or retires it"),
}


# Builds left before a count rule expires an image in use. Three days at the busiest repositories'
# usual pace (about three builds a day), so a daily run reports it with time to act.
COUNT_MARGIN = 10
ENDING_DAYS = 7       # an image main no longer names loses its live- tag within this many days
ENTRY_WARN_DAYS = 14  # before the last day of an entry in ecr-protected-images.txt


class CheckFailed(Exception):
    """The check could not do its work."""


# ─── pure part ───────────────────────────────────────────────────────────────
def parse_images(text: str, account: str) -> dict[tuple[str, str], set[str]]:
    """(repository, digest or tag) -> users. References to other registries are not ours to judge."""
    out: dict[tuple[str, str], set[str]] = {}
    for line in text.splitlines():
        user, _, ref = line.partition("\t")
        m = REF_RE.match(ref.strip())
        if m and m["account"] == account:
            out.setdefault((m["repo"], m["digest"] or m["tag"] or "latest"), set()).add(user)
    return out


def rule_matches(selection: dict, tags: list[str]) -> bool:
    status = selection["tagStatus"]
    if status == "any":
        return True
    if status == "untagged":
        return not tags
    # Every listed prefix/pattern must be matched by some tag of the image (ECR ANDs the list).
    patterns = [re.escape(p) + ".*" for p in selection.get("tagPrefixList", [])]
    patterns += [".*".join(map(re.escape, p.split("*"))) for p in selection.get("tagPatternList", [])]
    return bool(tags and patterns) and all(any(re.fullmatch(p, t) for t in tags) for p in patterns)


def governing_rule(policy: dict | None, tags: list[str]) -> dict | None:
    """The selection of the first rule by priority that matches the image."""
    for rule in sorted((policy or {}).get("rules", []), key=lambda r: r["rulePriority"]):
        if rule["action"]["type"] == "expire" and rule_matches(rule["selection"], tags):
            return rule["selection"]
    return None


def expiry_date(policy: dict | None, tags: list[str], pushed: dt.datetime) -> dt.datetime | None:
    """When the policy expires the image; None when no age rule governs it."""
    sel = governing_rule(policy, tags)
    if sel and sel["countType"] == "sinceImagePushed":
        return pushed + dt.timedelta(days=sel["countNumber"])
    return None


def count_governed(policy: dict | None, tags: list[str]) -> bool:
    return (governing_rule(policy, tags) or {}).get("countType") == "imageCountMoreThan"


def near_count_limit(images, details, policies, inventory, margin=COUNT_MARGIN) -> list[str]:
    """Images in use that a count rule expires after fewer than `margin` newer builds.

    inventory: repo -> every image of it as {tags, pushed}. An image a higher-priority rule protects
    still takes a place in the count, so all images the rule selects are counted.
    """
    found: dict[tuple[str, str], tuple[int, int, set[str]]] = {}
    for key, users in images.items():
        repo, detail = key[0], details[key]
        if detail is None or not count_governed(policies[repo], detail["tags"]):
            continue
        sel = governing_rule(policies[repo], detail["tags"])
        place = 1 + sum(i["pushed"] > detail["pushed"] and rule_matches(sel, i["tags"]) for i in inventory[repo])
        if sel["countNumber"] - place < margin:
            # A tag and a digest may name the same image: one finding, all users.
            old = found.get((repo, detail["digest"]), (0, 0, set()))[2]
            found[(repo, detail["digest"])] = (place, sel["countNumber"], old | users)
    out = []
    for (repo, digest), (place, limit, users) in sorted(found.items(), key=lambda x: (-x[1][0], x[0])):
        names = sorted(users)
        more = f" and {len(names) - 3} more" if len(names) > 3 else ""
        out.append(f"{repo}@{digest} is number {place} of the newest {limit} that are kept; "
                   f"used by {', '.join(names[:3])}{more}")
    return out


def evaluate(images, details, policies, upstream_has, now, days, known=None):
    """images: parse_images(). details: key -> {tags, pushed, digest} or None when absent from ECR.
    policies: repo -> policy or None. upstream_has(repo, digest_or_tag) -> True/False, or None when
    the repository is not a cache or upstream could not be asked. known: see KNOWN_MISSING.
    Returns ({"missing": [...], "expiring": [...], "excepted": [...]}, refetchable)."""
    findings, refetchable = {"missing": [], "expiring": [], "excepted": []}, []
    for key in sorted(images):
        repo, ident = key
        detail = details[key]
        if detail is None:
            when = "is no longer in ECR"
        else:
            due = expiry_date(policies[repo], detail["tags"], detail["pushed"])
            if due is None or due - now > dt.timedelta(days=days):
                continue
            when = f"expires {due:%Y-%m-%d}"
            ident = detail["digest"]
        answer = upstream_has(repo, ident)
        name = f"{repo}@{ident}" if ident.startswith("sha256:") else f"{repo}:{ident}"
        if answer is True:
            refetchable.append(name)
            continue
        why = "upstream does not have it" if answer is False else "no upstream copy could be confirmed"
        users = set(images[key])
        if detail is None:
            for user in sorted(users):
                until, reason = (known or {}).get((user, repo), (dt.date.min, ""))
                if now.date() <= until:
                    findings["excepted"].append(f"{name}; used by {user}; until {until}: {reason}")
                    users.discard(user)
            if not users:
                continue
        users = sorted(users)
        more = f" and {len(users) - 3} more" if len(users) > 3 else ""
        findings["missing" if detail is None else "expiring"].append(f"{name} {when}; {why}; used by {', '.join(users[:3])}{more}")
    return findings, refetchable


def names_image(refs, repo: str, detail: dict) -> bool:
    """refs: (repository, tag, digest) as the manifests write them; a digest wins over its tag."""
    return any(r == repo and (d == detail["digest"] if d else t in detail["tags"]) for r, t, d in refs)


def ending_protection(images, details, policies, inventory, head, recent, listed) -> list[str]:
    """Images in use whose live- tag is about to go, or is all that keeps them although main dropped them.

    Only an image some other rule would then expire is a finding. One whose only tag is live- keeps it
    (ecr-live-tags.py never removes an image's last tag).
    """
    found: dict[tuple[str, str], tuple[str, set[str]]] = {}
    for key, users in images.items():
        repo, detail = key[0], details[key]
        if detail is None or not any(t.startswith("live-") for t in detail["tags"]):
            continue
        if (repo, detail["digest"]) in listed or names_image(head, repo, detail):
            continue
        rest = [t for t in detail["tags"] if not t.startswith("live-")]
        sel = governing_rule(policies[repo], rest) if rest else None
        if not sel:
            continue
        past = ""
        if sel["countType"] == "imageCountMoreThan":
            place = 1 + sum(i["pushed"] > detail["pushed"] and rule_matches(sel, i["tags"]) for i in inventory[repo])
            if place > sel["countNumber"]:
                past = f"; it is number {place} and only the newest {sel['countNumber']} are kept without the tag"
        ending = not names_image(recent, repo, detail)
        if ending or past:
            when = f"loses its live- tag within {ENDING_DAYS} days" if ending else "keeps its live- tag for now"
            old = found.get((repo, detail["digest"]), ("", set()))[1]
            found[(repo, detail["digest"])] = (f"{when}, main no longer names it{past}", old | users)
    out = []
    for (repo, digest), (why, users) in sorted(found.items()):
        names = sorted(users)
        more = f" and {len(names) - 3} more" if len(names) > 3 else ""
        out.append(f"{repo}@{digest} {why}; used by {', '.join(names[:3])}{more}")
    return out


def ending_entries(listed, today: dt.date) -> list[str]:
    return [f"{repo}@{digest} until {until}" for (repo, digest), until in sorted(listed.items())
            if until - today <= dt.timedelta(days=ENTRY_WARN_DAYS)]


# ─── AWS and upstream ────────────────────────────────────────────────────────
def aws(*args: str, absent: tuple[str, ...] = ()):
    p = subprocess.run(["aws", *args, "--output", "json"], capture_output=True, text=True)
    if p.returncode == 0:
        return json.loads(p.stdout or "{}")
    if any(f"({code})" in p.stderr for code in absent):
        return None
    raise CheckFailed(f"aws {' '.join(args[:2])}: {p.stderr.strip()[-300:]}")


def parse_time(value) -> dt.datetime:
    """aws-cli v2 prints ISO 8601; v1, which the in-cluster image ships, prints epoch seconds."""
    if isinstance(value, (int, float)):
        return dt.datetime.fromtimestamp(value, dt.timezone.utc)
    return dt.datetime.fromisoformat(value)


def read_policy(repo: str) -> dict | None:
    out = aws("ecr", "get-lifecycle-policy", "--repository-name", repo,
              absent=("LifecyclePolicyNotFoundException", "RepositoryNotFoundException"))
    return json.loads(out["lifecyclePolicyText"]) if out else None


def read_detail(key: tuple[str, str]) -> dict | None:
    repo, ident = key
    field = "imageDigest" if ident.startswith("sha256:") else "imageTag"
    out = aws("ecr", "describe-images", "--repository-name", repo, "--image-ids", f"{field}={ident}",
              absent=("ImageNotFoundException", "RepositoryNotFoundException"))
    if not out:
        return None
    d = out["imageDetails"][0]
    return {"tags": d.get("imageTags", []), "digest": d["imageDigest"],
            "pushed": parse_time(d["imagePushedAt"])}


def load_tagger():
    """ecr-live-tags.py, which owns the live- tags: its reading of main and of the list is the one that counts."""
    spec = importlib.util.spec_from_file_location("ecr_live_tags", REPO / ".github/scripts/ecr-live-tags.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def read_protection(now: dt.datetime):
    """(references on main now, references within the days that keep a tag ENDING_DAYS longer, list)."""
    tagger = load_tagger()
    os.chdir(REPO)  # the tagger runs git and opens its list relative to the repository
    days = tagger.WINDOW_DAYS - ENDING_DAYS
    try:
        commits = tagger.sh("git", "log", "--first-parent", "--format=%cI", "HEAD").split()
        if not commits or now - min(map(dt.datetime.fromisoformat, commits)) < dt.timedelta(days=days):
            raise CheckFailed(f"the checkout has less than {days} days of history")
        head, recent = tagger.head_refs(), tagger.refs_in_window(days)
    except subprocess.CalledProcessError as e:
        raise CheckFailed(f"git: {e.stderr.strip()[-300:]}") from e
    if not head:
        raise CheckFailed("main names no image: its manifests were not read")
    listed = tagger.parse_protected(pathlib.Path(tagger.PROTECTED_FILE).read_text(encoding="utf-8"))
    return head, recent, listed


def read_inventory(repo: str) -> list[dict]:
    """Every image of the repository; the CLI follows the pages itself."""
    return [{"tags": d.get("imageTags", []), "pushed": parse_time(d["imagePushedAt"])}
            for d in aws("ecr", "describe-images", "--repository-name", repo)["imageDetails"]]


def upstream_probe(cache_rules: dict[str, str]):
    """Ask the upstream registry, anonymously, whether it serves the manifest."""
    def head(url: str, token: str | None) -> int:
        headers = {"Accept": ACCEPT, **({"Authorization": f"Bearer {token}"} if token else {})}
        req = urllib.request.Request(url, headers=headers, method="HEAD")
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status

    def probe(repo: str, ident: str) -> bool | None:
        prefix, _, path = repo.partition("/")
        if prefix not in cache_rules or not path:
            return None
        url = f"https://{cache_rules[prefix]}/v2/{path}/manifests/{ident}"
        for _attempt in range(3):
            try:
                try:
                    return head(url, None) == 200
                except urllib.error.HTTPError as e:
                    if e.code != 401:
                        raise
                    challenge = dict(re.findall(r'(\w+)="([^"]*)"', e.headers.get("WWW-Authenticate", "")))
                query = urllib.parse.urlencode({"service": challenge.get("service", ""),
                                                "scope": f"repository:{path}:pull"})
                with urllib.request.urlopen(f"{challenge['realm']}?{query}", timeout=20) as r:
                    body = json.load(r)
                return head(url, body.get("token") or body["access_token"]) == 200
            except urllib.error.HTTPError as e:
                if e.code == 404:
                    return False
            except (OSError, KeyError, ValueError):
                pass
        return None
    return probe


def run(path: str, days: int) -> int:
    text = pathlib.Path(path).read_text()
    account = aws("sts", "get-caller-identity")["Account"]
    images = parse_images(text, account)
    if not images:
        raise CheckFailed("the capture names no image in this registry: nothing was observed")
    rules = {r["ecrRepositoryPrefix"]: r["upstreamRegistryUrl"]
             for r in aws("ecr", "describe-pull-through-cache-rules")["pullThroughCacheRules"]}
    repos = sorted({r for r, _ in images})
    with ThreadPoolExecutor(4) as pool:
        policies = dict(zip(repos, pool.map(read_policy, repos), strict=True))
        details = dict(zip(images, pool.map(read_detail, images), strict=True))
        counted = sorted({k[0] for k, d in details.items() if d and count_governed(policies[k[0]], d["tags"])})
        inventory = dict(zip(counted, pool.map(read_inventory, counted), strict=True))
    now = dt.datetime.now(dt.timezone.utc)
    head, recent, listed = read_protection(now)
    findings, refetchable = evaluate(images, details, policies, upstream_probe(rules), now, days, KNOWN_MISSING)
    findings["ending"] = ending_protection(images, details, policies, inventory, head, recent, listed)
    findings["entries"] = ending_entries(listed, now.date())
    findings["near"] = near_count_limit(images, details, policies, inventory)
    print(f"{len(images)} images in use from {len(repos)} repositories; window {days} days.")
    print(f"{len(refetchable)} due or gone, but upstream still serves them.")
    for kind, title in (("excepted", "already missing, known, with a dated exception"),
                        ("missing", "ALREADY MISSING, the next pull fails"),
                        ("expiring", f"IN USE and cannot be pulled again after expiry within {days} days"),
                        ("near", f"IN USE, without a live- tag and fewer than {COUNT_MARGIN} builds from expiry"),
                        ("ending", "IN USE, protected only until the live- tag goes"),
                        ("entries", f"listed in ecr-protected-images.txt, {ENTRY_WARN_DAYS} days or less left")):
        if findings[kind]:
            print(f"{len(findings[kind])} image(s) {title}:")
            for f in findings[kind]:
                print(f"  - {f}")
    if not any(found for kind, found in findings.items() if kind != "excepted"):
        print("OK: no other image in use is missing or about to become impossible to pull.")
        return 0
    if findings["missing"] or findings["expiring"]:
        print("Fix: rebuild the image with a new build date in its tag and roll the workload.")
    if findings["near"] or findings["ending"]:
        print("Fix: add the digest to .github/scripts/ecr-protected-images.txt, or roll the workload to a newer build.")
    if findings["entries"]:
        print("Fix: remove or extend the entry; the header of ecr-protected-images.txt says how.")
    return 1


# ─── wiring and self-test ────────────────────────────────────────────────────
def check_wiring(cronjob: pathlib.Path = CRONJOB, app: pathlib.Path = APP) -> list[str]:
    """The check runs in the cluster; a detector that is not deployed looks like one with no findings."""
    if not cronjob.exists():
        return [f"missing {cronjob.name}: the check runs nowhere"]
    # Comments are not wiring: a commented-out call must not satisfy this.
    text = "\n".join(l for l in cronjob.read_text().splitlines() if not l.lstrip().startswith("#"))
    needed = {"kind: CronJob": "declares no CronJob", SCRIPT_REL: "does not call the committed script",
              ".github/scripts/ecr-live-tags.py": "does not fetch the tagger the script reads main with",
              ".github/scripts/ecr-protected-images.txt": "does not fetch the list of protected images",
              **{f" /{path}": f"does not check out {path}: git would fetch its files one by one and the Job time out"
                 for path in load_tagger().SCAN_PATHS},
              '--shallow-since="10 days ago"': "does not fetch the history the script reads",
              "get pods -A": "does not capture pods", "get cronjobs -A": "does not capture CronJobs",
              "clusters.postgresql.cnpg.io -A": "does not capture database clusters",
              "in containerStatuses initContainerStatuses ephemeralContainerStatuses;":
                  "does not capture the digests of every container kind",
              "range .status.'$kind'": "does not capture pulled digests",
              "range .spec.'$kind'": "does not capture containers that cannot pull",
              "deployments.apps,statefulsets.apps,daemonsets.apps,rollouts.argoproj.io -A":
                  "does not capture workloads scaled to zero",
              '"/bin/sh", "-ec"': "does not stop when a capture command fails",
              "--days 14 || exit 1\n": "does not fail the Job on a finding, so no alert fires"}
    problems = [f"{cronjob.name} {msg}" for needle, msg in needed.items() if needle not in text]
    if "|| true" in text:
        problems.append(f"{cronjob.name} ignores a failed command, so half a capture could read as a full one")
    if "suspend: true" in text:
        problems.append(f"{cronjob.name} is suspended")
    if not app.exists():
        problems.append(f"missing {app.name}: the CronJob is not registered with Argo CD")
    return problems


def exit_codes(reg: str, digest: str) -> dict[str, bool]:
    """main() end to end against a fake aws and a fake upstream: every way of not knowing is not 0."""
    import contextlib
    import io
    import tempfile
    import types
    import unittest.mock as mock
    replies = {
        "get-caller-identity": {"Account": reg.split(".")[0]},
        "describe-pull-through-cache-rules":
            {"pullThroughCacheRules": [{"ecrRepositoryPrefix": "ghcr", "upstreamRegistryUrl": "up.example"}]},
        "get-lifecycle-policy": {"lifecyclePolicyText": json.dumps({"rules": [{
            "rulePriority": 1, "action": {"type": "expire"},
            "selection": {"tagStatus": "any", "countType": "sinceImagePushed", "countNumber": 60}}]})},
        "describe-images": {"imageDetails": [{"imageDigest": digest, "imagePushedAt": 0}]},
    }

    def count_rule(limit: int) -> dict:
        return {"lifecyclePolicyText": json.dumps({"rules": [{
            "rulePriority": 1, "action": {"type": "expire"},
            "selection": {"tagStatus": "any", "countType": "imageCountMoreThan", "countNumber": limit}}]})}

    def code(upstream, denied=None, error="AccessDeniedException", capture=f"ns/p\t{reg}/ghcr/x@{digest}\n",
             policy=None, protection=(set(), set(), {})):
        def fake_run(cmd, **_):
            if cmd[2] == denied:
                return types.SimpleNamespace(returncode=254, stdout="", stderr=f"An error occurred ({error})")
            reply = policy if policy and cmd[2] == "get-lifecycle-policy" else replies[cmd[2]]
            return types.SimpleNamespace(returncode=0, stdout=json.dumps(reply), stderr="")

        def fake_open(*_a, **_k):
            if upstream == 200:
                return contextlib.nullcontext(types.SimpleNamespace(status=200))
            raise urllib.error.HTTPError("u", upstream, "", {}, None)
        with tempfile.NamedTemporaryFile("w", suffix=".tsv") as f, \
                mock.patch.object(subprocess, "run", fake_run), \
                mock.patch.object(urllib.request, "urlopen", fake_open), \
                mock.patch.dict(globals(), {"read_protection": lambda _now: protection}), \
                mock.patch.object(sys, "argv", ["x", "--images", f.name]), \
                contextlib.redirect_stdout(io.StringIO()):
            f.write(capture)
            f.flush()
            return main()
    return {
        "exit 1: expired and upstream answers 404": code(404) == 1,
        "exit 1: expired and upstream answers 500": code(500) == 1,
        "exit 1: a count rule is about to expire it, although upstream serves it":
            code(200, policy=count_rule(COUNT_MARGIN)) == 1,
        "exit 1: a list entry is about to end": code(200, protection=(set(), set(), {("x", digest): dt.date.min})) == 1,
        "exit 0: a count rule with room left": code(200, policy=count_rule(COUNT_MARGIN + 1)) == 0,
        "exit 1: gone from ECR and from upstream": code(404, "describe-images", "ImageNotFoundException") == 1,
        "exit 0: expired but upstream serves it": code(200) == 0,
        "exit 2: empty capture": code(200, capture="") == 2,
        "exit 2: any refused AWS call": all(code(200, denied=c) == 2 for c in replies),
    }


def self_test() -> int:
    acct, now = "123456789012", dt.datetime(2027, 2, 10, tzinfo=dt.timezone.utc)
    reg = f"{acct}.dkr.ecr.eu-north-1.amazonaws.com"
    a, b, c, d = ("sha256:" + x * 64 for x in "abcd")
    images = parse_images(
        f"ns/patched\t{reg}/ghcr/x/db@{a}\nns/patched2\tdocker-pullable://{reg}/ghcr/x/db:1-20261226@{a}\n"
        f"ns/cached\t{reg}/ghcr/x/tool:v1@{b}\nns/job\t{reg}/quay/y/z:v2\nns/new\t{reg}/ghcr/x/db@{c}\n"
        f"ns/foreign\t999999999999.dkr.ecr.eu-north-1.amazonaws.com/eks/pause@{d}\nns/none\t\n", acct)

    def rule(prio, days, **sel):
        return {"rulePriority": prio, "action": {"type": "expire"},
                "selection": {"countType": "sinceImagePushed", "countNumber": days, **sel}}
    cache = rule(10, 60, tagStatus="any")
    old = {"rules": [cache]}
    new = {"rules": [cache, rule(1, 365, tagStatus="tagged", tagPatternList=["*-202*"])]}
    pushed = dt.datetime(2026, 12, 26, tzinfo=dt.timezone.utc)   # 60 days later is 2027-02-24
    details = {
        ("ghcr/x/db", a): {"tags": ["1-20261226"], "digest": a, "pushed": pushed},
        ("ghcr/x/tool", b): {"tags": ["v1"], "digest": b, "pushed": pushed},
        ("quay/y/z", "v2"): None,
        ("ghcr/x/db", c): {"tags": [], "digest": c, "pushed": now},
    }
    have = {b: True, "v2": True}

    def ev(policy, upstream=lambda _r, i: have.get(i, False), det=details, days=14):
        found, again = evaluate(images, det, {r: policy for r, _ in images}, upstream, now, days)
        return found["missing"] + found["expiring"], again

    def ev_known(users: dict, at=now, missing=True, policy=old):
        """Findings for images of openbank-x (digest -> users) with an exception for ns/idle."""
        imgs = {("openbank-x", i): set(u) for i, u in users.items()}
        det = {k: None if missing else {"tags": [], "digest": k[1], "pushed": pushed} for k in imgs}
        known = {("ns/idle", "openbank-x"): (now.date(), "why")}
        found = evaluate(imgs, det, {"openbank-x": policy}, lambda *_: None, at, 14, known)[0]
        return {k: len(v) for k, v in found.items()}

    many = {"rulePriority": 1, "action": {"type": "expire"},
            "selection": {"tagStatus": "tagged", "tagPrefixList": ["live-"],
                          "countType": "imageCountMoreThan", "countNumber": 9}}
    builds = {**many, "rulePriority": 10,
              "selection": {**many["selection"], "tagPrefixList": ["sandbox-"], "countNumber": 50}}

    live = {**many, "selection": {**many["selection"], "countNumber": 1000}}

    def near(newer: int, tags=("sandbox-old",), newer_tags=("sandbox-n", "live-n")):
        """Findings for one running image with `newer` later builds in a keep-50 repository."""
        key = ("openbank-x", a)
        stock = [{"tags": list(newer_tags), "pushed": now}] * newer + [{"tags": list(tags), "pushed": pushed}]
        by_tag = ("openbank-x", "sandbox-old")
        return near_count_limit({key: {"ns/p"}, by_tag: {"ns/q"}},
                                {k: {"tags": list(tags), "digest": a, "pushed": pushed} for k in (key, by_tag)},
                                {"openbank-x": {"rules": [builds, live]}}, {"openbank-x": stock})

    def ending(head=(), recent=(), listed=(), newer=0, tags=("sandbox-old", "live-a")):
        key = ("openbank-x", a)
        detail = {"tags": list(tags), "digest": a, "pushed": pushed}
        stock = [{"tags": ["sandbox-n"], "pushed": now}] * newer
        return ending_protection({key: {"ns/p"}}, {key: detail}, {"openbank-x": {"rules": [builds, live]}},
                                 {"openbank-x": stock}, set(head), set(recent), dict.fromkeys(listed))
    pin, by_name = ("openbank-x", "sandbox-old", a), ("openbank-x", "sandbox-old", None)

    def history(age_days: int, refs=(pin,)) -> str:
        """read_protection() on a checkout whose oldest commit has this age."""
        import types
        import unittest.mock as mock
        asked = []
        fake = types.SimpleNamespace(
            WINDOW_DAYS=14, sh=lambda *_: (now - dt.timedelta(days=age_days)).isoformat(),
            head_refs=lambda: set(refs), refs_in_window=lambda d: asked.append(d) or set(),
            parse_protected=lambda _t: {}, PROTECTED_FILE=str(pathlib.Path(__file__).resolve()))
        with mock.patch.dict(globals(), {"load_tagger": lambda: fake}):
            try:
                read_protection(now)
            except CheckFailed:
                return "failed"
        return f"read {asked}"
    both = rule(1, 1, tagStatus="tagged", tagPatternList=["a*", "*z"])["selection"]
    missing = pathlib.Path("/nonexistent/x.yaml")

    def broken(old_text: str, new_text: str) -> bool:
        """True when the wiring check notices this edit of the real CronJob."""
        import tempfile
        real = CRONJOB.read_text()
        with tempfile.TemporaryDirectory() as tmp:
            edited = pathlib.Path(tmp) / "x.yaml"
            edited.write_text(real.replace(old_text, new_text))
            return old_text in real and check_wiring(cronjob=edited) != []
    checks = {
        "references: digest wins, users merge, foreign registry and blanks skipped":
            set(images) == set(details) and images[("ghcr/x/db", a)] == {"ns/patched", "ns/patched2"},
        "NEGATIVE CASE: old policy, patched image due in 14 days, not upstream -> finding":
            len(ev(old)[0]) == 1 and "2027-02-24" in ev(old)[0][0] and a in ev(old)[0][0],
        "new policy keeps the same image -> no finding": ev(new)[0] == [],
        "due or gone but upstream serves it -> no finding": len(ev(old)[1]) == 2,
        "outside the window -> no finding": ev(old, days=13)[0] == [],
        "upstream cannot be asked -> finding, not silence": len(ev(old, lambda *_: None)[0]) == 3,
        "gone from ECR and from upstream -> finding":
            "no longer in ECR" in " ".join(ev(new, lambda *_: False)[0]),
        "exception: holds through its last day": ev_known({a: ["ns/idle"]}) ==
            {"missing": 0, "expiring": 0, "excepted": 1},
        "exception: fails again the day after": ev_known({a: ["ns/idle"]}, now + dt.timedelta(days=1)) ==
            {"missing": 1, "expiring": 0, "excepted": 0},
        "exception: does not hide a second missing image": ev_known({a: ["ns/idle"], b: ["ns/other"]}) ==
            {"missing": 1, "expiring": 0, "excepted": 1},
        "exception: does not hide another user of the same image": ev_known({a: ["ns/idle", "ns/other"]}) ==
            {"missing": 1, "expiring": 0, "excepted": 1},
        "exception: does not cover an image that is still due to expire":
            ev_known({a: ["ns/idle"]}, missing=False) == {"missing": 0, "expiring": 1, "excepted": 0},
        "exception: every real entry has a reason and a date":
            all(isinstance(d, dt.date) and why for d, why in KNOWN_MISSING.values()),
        "count rule has no date": expiry_date({"rules": [many, cache]}, ["live-1"], pushed) is None,
        "count rule: 9 builds left -> one finding with its place and every user":
            len(near(40)) == 1 and all(x in near(40)[0] for x in ("number 41 of", "ns/p, ns/q")),
        "count rule: 10 builds left -> no finding": near(39) == [],
        "count rule: a live- tag protects at any place": near(300, ("sandbox-old", "live-a")) == [],
        "count rule: builds the rule does not select take no place": near(300, newer_tags=("v1",)) == [],
        "ending: main dropped it before the last 7 days -> finding": "within 7 days" in "".join(ending()),
        "ending: main names it now, by digest or by tag -> no finding":
            ending(head=[pin]) == ending(head=[by_name]) == ending(head=[pin], newer=300) == [],
        "ending: another digest under the same tag does not protect it":
            len(ending(head=[("openbank-x", "sandbox-old", b)])) == 1,
        "ending: another repository does not protect it": len(ending(head=[("openbank-y", None, a)])) == 1,
        "ending: main named it within the last 7 days -> no finding": ending(recent=[pin], newer=49) == [],
        "ending: the same image past the count -> finding": "number 51 and" in "".join(ending(recent=[pin], newer=50)),
        "ending: a listed image -> no finding": ending(listed=[("openbank-x", a)], newer=300) == [],
        "ending: nothing would expire it without the tag -> no finding":
            ending(tags=("v1", "live-a")) == ending(tags=("live-a",)) == [],
        "entries: reported from 14 days before the last day, not earlier":
            [len(ending_entries({("x", a): now.date() + dt.timedelta(days=d)}, now.date())) for d in (15, 14, -1)]
            == [0, 1, 1],
        "history: 7 days are enough and are what is asked for": history(7) == "read [7]",
        "history: a shorter checkout fails, it does not read as 'dropped'": history(6) == "failed",
        "history: no reference on main fails": history(7, refs=()) == "failed",
        "no policy has no date": expiry_date(None, [], pushed) is None,
        "untagged rule ignores tagged images":
            expiry_date({"rules": [rule(1, 1, tagStatus="untagged")]}, ["t"], pushed) is None,
        "patterns in one rule are ANDed": rule_matches(both, ["a1", "1z"]) and not rule_matches(both, ["a1"]),
        "both aws-cli time formats are read":
            parse_time(1798243200.0) == parse_time("2026-12-26T01:00:00+01:00") == pushed,
        "wiring: real repository is wired": check_wiring() == [],
        "wiring: absent CronJob is reported": check_wiring(cronjob=missing) != [],
        "wiring: absent Application is reported": check_wiring(app=missing) != [],
        "wiring: a file without the call is reported": check_wiring(cronjob=APP) != [],
        "wiring: a swallowed exit code is reported": broken("|| exit 1", "|| true # exit 1"),
        "wiring: a capture whose failure is ignored is reported":
            broken(">> /tmp/images.tsv", ">> /tmp/images.tsv || true"),
        "wiring: a checkout without history, tagger or list is reported":
            all(broken(x, "x") for x in ('--shallow-since="10 days ago"', "ecr-live-tags.py", "ecr-protected-images.txt")),
        "wiring: a checkout without a searched path is reported":
            all(broken(x, "") for x in (" /openbank-infra/gitops/", " /openbank-infra/aws/envs/sandbox-platform/arc-runners.tf")),
        "wiring: a shell that ignores errors is reported": broken('"-ec"', '"-c"'),
        "wiring: a suspended CronJob is reported": broken("  schedule:", "  suspend: true\n  schedule:"),
        "wiring: a dropped capture is reported":
            all(broken(x, "x") for x in ("containerStatuses", "range .status.'$kind'", "range .spec.'$kind'", "rollouts.argoproj.io -A")),
        **exit_codes(reg, a),
    }
    for name, ok in checks.items():
        print(f"  {'ok  ' if ok else 'FAIL'} {name}")
    print(f"SUBJECTS={len(checks)}")
    return 0 if all(checks.values()) else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    mode = ap.add_mutually_exclusive_group(required=True)
    mode.add_argument("--images")
    mode.add_argument("--self-test", action="store_true")
    mode.add_argument("--check-wiring", action="store_true")
    ap.add_argument("--days", type=int, default=14)
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    if args.check_wiring:
        problems = check_wiring()
        captures = CRONJOB.read_text().count(">> /tmp/images.tsv") if CRONJOB.exists() else 0
        print(f"SUBJECTS={captures}  # cluster captures the CronJob makes")
        print("\n".join(f"FAIL: {p}" for p in problems) or "OK: image-expiry-watch is wired.")
        return 1 if problems else 0
    try:
        return run(args.images, args.days)
    except (CheckFailed, OSError, KeyError, TypeError, ValueError) as e:
        print(f"CHECK FAILED, nothing can be concluded: {e}")
        return 2


if __name__ == "__main__":
    sys.exit(main())
