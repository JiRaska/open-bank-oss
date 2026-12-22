#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Open reviewed, signed direct Gradle dependency fix PRs for actionable triage.

KEV, Critical and High issues enter priority order; runtime-only opaque issues and
transitive/BOM dependencies require separate review. Check the exact current and candidate
versions through OSV, and use the GitHub App commit mutation for signature evidence.
The workflow never arms a PR or changes main. Offline matching tests: --self-test.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import sys
import urllib.error
import urllib.request
from pathlib import Path

API = "https://api.github.com"
TOKEN = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN", "")
REPO = os.environ.get("GITHUB_REPOSITORY", "")
KEV_LABEL = "kev-listed"
TITLE_RE = re.compile(r"^VEX triage:\s*(CVE-\d{4}-\d+)$")
CATALOG = Path("openbank-libs/gradle/libs.versions.toml")
BRANCH_PREFIX = "security/vex-hotfix"
ACTIONABLE_LABELS = {KEV_LABEL, "severity:critical", "severity:high"}


# ── pure, offline-testable halves ────────────────────────────────────────────

def parse_catalog(text: str) -> dict[str, tuple[str, str]]:
    """module 'group:artifact' -> (version_key, pinned_version) for libraries whose
    version is a `version.ref` into [versions] or an inline `version = "..."`.
    Entries with neither (BOM-managed) are intentionally absent from the result."""
    versions = dict(re.findall(r'^([a-z0-9-]+)\s*=\s*"([^"]+)"', text, re.M))
    out: dict[str, tuple[str, str]] = {}
    for m in re.finditer(
        r'^([a-z0-9-]+)\s*=\s*\{\s*module\s*=\s*"([^"]+)"([^}]*)}', text, re.M
    ):
        alias, module, rest = m.group(1), m.group(2), m.group(3)
        ref = re.search(r'version\.ref\s*=\s*"([^"]+)"', rest)
        inl = re.search(r'version\s*=\s*"([^"]+)"', rest)
        ver = versions.get(ref.group(1)) if ref else (inl.group(1) if inl else None)
        if ver:
            out[module] = (alias, ver)
    return out


def osv_fixed_versions(doc: dict) -> dict[str, str]:
    """Maven 'group:artifact' -> lowest fixed version, from an OSV vuln document."""
    out: dict[str, str] = {}
    for aff in doc.get("affected") or []:
        pkg = aff.get("package") or {}
        if pkg.get("ecosystem") != "Maven":
            continue
        name = pkg.get("name", "")
        for rng in aff.get("ranges") or []:
            for ev in rng.get("events") or []:
                fixed = ev.get("fixed")
                if fixed and (name not in out or version_key(fixed) < version_key(out[name])):
                    out[name] = fixed
    return out


def version_key(v: str) -> tuple:
    parts = re.split(r"[.\-+]", v)
    return tuple(int(p) if p.isdigit() else 0 for p in parts)


def is_upgrade(pinned: str, fixed: str) -> bool:
    return version_key(fixed) > version_key(pinned)


def bump_catalog(text: str, alias: str, new_version: str) -> str:
    """Rewrite the [versions] line for `alias`'s version.ref target — the alias line
    itself never carries the number in this catalog's convention."""
    # find the library's version.ref
    m = re.search(
        rf'^{re.escape(alias)}\s*=\s*\{{[^}}]*version\.ref\s*=\s*"([^"]+)"[^}}]*\}}',
        text, re.M)
    if not m:
        raise ValueError(f"{alias}: no version.ref (inline versions are not bumped)")
    key = m.group(1)
    new_text, n = re.subn(rf'^({re.escape(key)}\s*=\s*")[^"]+(")', rf"\g<1>{new_version}\g<2>",
                          text, count=1, flags=re.M)
    if n != 1:
        raise ValueError(f"version key '{key}' not found exactly once in [versions]")
    return new_text


def self_test() -> int:
    bad = 0
    cat = (
        "[versions]\nlogback = \"1.5.6\"\nquarkus = \"3.38.0\"\n\n"
        "[libraries]\n"
        "logback-classic = { module = \"ch.qos.logback:logback-classic\", version.ref = \"logback\" }\n"
        "quarkus-rest = { module = \"io.quarkus:quarkus-rest\" }\n"  # BOM-managed: absent from map
    )
    pins = parse_catalog(cat)
    if pins.get("ch.qos.logback:logback-classic") != ("logback-classic", "1.5.6"):
        print("self-test FAIL: catalog parse"); bad += 1
    if "io.quarkus:quarkus-rest" in pins:
        print("self-test FAIL: BOM-managed entry must not be pinnable"); bad += 1
    doc = {"affected": [
        {"package": {"ecosystem": "Maven", "name": "ch.qos.logback:logback-classic"},
         "ranges": [{"events": [{"introduced": "0"}, {"fixed": "1.5.13"}]}]},
        {"package": {"ecosystem": "npm", "name": "left-pad"},
         "ranges": [{"events": [{"introduced": "0"}, {"fixed": "9.9.9"}]}]},
    ]}
    fixed = osv_fixed_versions(doc)
    if fixed != {"ch.qos.logback:logback-classic": "1.5.13"}:
        print("self-test FAIL: fixed-version extraction"); bad += 1
    if fixed_candidate(doc, "CVE-2026-1234", "ch.qos.logback:logback-classic", "1.5.6",
                       lambda module, version, ids: version == "1.5.6") != "1.5.13":
        print("self-test FAIL: exact OSV confirmation"); bad += 1
    if fixed_candidate(doc, "CVE-2026-1234", "ch.qos.logback:logback-classic", "1.5.6",
                       lambda module, version, ids: None) is not None:
        print("self-test FAIL: missing OSV evidence accepted"); bad += 1
    if not is_upgrade("1.5.6", "1.5.13") or is_upgrade("1.5.13", "1.5.6"):
        print("self-test FAIL: version comparison"); bad += 1
    bumped = bump_catalog(cat, "logback-classic", "1.5.13")
    if 'logback = "1.5.13"' not in bumped or 'quarkus = "3.38.0"' not in bumped:
        print("self-test FAIL: catalog bump rewrote the wrong line"); bad += 1
    try:
        bump_catalog(cat, "quarkus-rest", "9.9.9")
        print("self-test FAIL: BOM-managed alias must refuse the bump"); bad += 1
    except ValueError:
        pass
    print("vex-hotfix self-test: " + ("clean" if not bad else f"{bad} failure(s)"))
    return 1 if bad else 0


# ── networked halves ─────────────────────────────────────────────────────────

def gh(url: str, method: str = "GET", body: dict | None = None):
    req = urllib.request.Request(
        url, method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Authorization": f"Bearer {TOKEN}", "Accept": "application/vnd.github+json",
                 "X-GitHub-Api-Version": "2022-11-28", "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read() or "{}")


def osv_doc(cve: str) -> dict | None:
    try:
        with urllib.request.urlopen(f"https://api.osv.dev/v1/vulns/{cve}", timeout=15) as r:
            return json.loads(r.read())
    except (urllib.error.URLError, json.JSONDecodeError, TimeoutError) as e:
        print(f"::warning::{cve}: OSV unreachable ({e}) — skipped this run")
        return None


def label_names(issue: dict) -> set[str]:
    return {entry.get("name", "") for entry in issue.get("labels", [])}


def actionable_issues() -> list[dict]:
    out: list[dict] = []
    page = 1
    while True:
        batch = gh(f"{API}/repos/{REPO}/issues?state=open&labels=vex-triage&per_page=100&page={page}")
        if not batch:
            break
        out.extend(it for it in batch if TITLE_RE.fullmatch(it.get("title", ""))
                   and label_names(it) & ACTIONABLE_LABELS and "pull_request" not in it)
        page += 1
    return sorted(out, key=lambda it: (0 if KEV_LABEL in label_names(it) else
                                     1 if "severity:critical" in label_names(it) else 2,
                                     it.get("created_at", ""), it["number"]))


def affected(module: str, version: str, identifiers: set[str]) -> bool | None:
    """Ask OSV about this exact installed/candidate version. Unknown fails closed."""
    req = urllib.request.Request("https://api.osv.dev/v1/query", method="POST",
                                 data=json.dumps({"package": {"ecosystem": "Maven", "name": module},
                                                  "version": version}).encode(),
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=15) as response:
            data = json.loads(response.read())
        if not isinstance(data, dict) or not isinstance(data.get("vulns", []), list):
            return None
        return any(identifiers & ({v.get("id")} | set(v.get("aliases", []))) for v in data.get("vulns", []))
    except (urllib.error.URLError, json.JSONDecodeError, TimeoutError, TypeError):
        return None


def fixed_candidate(doc: dict, cve: str, module: str, current: str, check=affected) -> str | None:
    """Select an upstream fixed version confirmed by both exact-version queries."""
    identifiers = {cve, doc.get("id")} | set(doc.get("aliases", []))
    if check(module, current, identifiers) is not True:
        return None
    if not re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", current):
        return None
    candidates = {event["fixed"] for entry in doc.get("affected", [])
                  if entry.get("package", {}).get("ecosystem") == "Maven"
                  and entry.get("package", {}).get("name") == module
                  for range_ in entry.get("ranges", []) for event in range_.get("events", [])
                  if isinstance(event.get("fixed"), str) and re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", event["fixed"])
                  and is_upgrade(current, event["fixed"])}
    for candidate in sorted(candidates, key=version_key):
        if check(module, candidate, identifiers) is False:
            return candidate
    return None


def open_hotfix_pr(cve: str, issue: dict, module: str, alias: str, pinned: str, fixed: str,
                   dry: bool) -> None:
    suffix = hashlib.sha256(module.encode()).hexdigest()[:10]
    branch = f"{BRANCH_PREFIX}-{cve.lower()}-{suffix}"
    title = f"fix(security): bump {module.split(':')[1]} to {fixed} for {cve}"
    body = (f"## Summary\n\nUpdate the direct Gradle pin for {module} from {pinned} to {fixed}. "
            f"OSV confirms the current version is affected and the proposed version no longer "
            f"matches this advisory. Required CI and human review apply.\n\nRefs #{issue['number']}\n")
    if dry:
        print(f"[dry-run] would open reviewed PR for {cve} (issue #{issue['number']})")
        return
    owner = REPO.split('/')[0]
    for previous in (branch, f"security/kev-hotfix-{cve.lower()}"):
        if gh(f"{API}/repos/{REPO}/pulls?state=open&head={owner}:{previous}"):
            print(f"PR already open for {cve} — skipping")
            return
    base = gh(f"{API}/repos/{REPO}/git/ref/heads/main")["object"]["sha"]
    # Re-read the catalog at the exact base being changed, avoiding a stale checkout.
    content = gh(f"{API}/repos/{REPO}/contents/{CATALOG}?ref={base}")
    text = base64.b64decode(content["content"]).decode()
    if parse_catalog(text).get(module) != (alias, pinned):
        print(f"{cve}: catalog pin changed; retry next run")
        return
    bumped = bump_catalog(text, alias, fixed)
    try:
        ref = gh(f"{API}/repos/{REPO}/git/ref/heads/{branch}")
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise
        ref = gh(f"{API}/repos/{REPO}/git/refs", "POST", {"ref": f"refs/heads/{branch}", "sha": base})
    branch_head = ref["object"]["sha"]
    mutation = """mutation($input: CreateCommitOnBranchInput!) {
      createCommitOnBranch(input: $input) { commit { oid signature { isValid state } } }
    }"""
    if branch_head == base:
        commit = gh(f"{API}/graphql", "POST", {"query": mutation, "variables": {"input": {
        "branch": {"repositoryNameWithOwner": REPO, "branchName": branch}, "expectedHeadOid": base,
        "message": {"headline": title, "body": f"Refs #{issue['number']}"},
        "fileChanges": {"additions": [{"path": str(CATALOG),
                                        "contents": base64.b64encode(bumped.encode()).decode()}]},
        }}})
        signature = (commit.get("data", {}).get("createCommitOnBranch", {}).get("commit", {}).get("signature") or {})
        if commit.get("errors") or not signature.get("isValid"):
            raise ValueError("GitHub App commit signature verification failed")
    else:
        # Recover an interrupted PR creation only if exactly the intended signed commit exists.
        previous = gh(f"{API}/repos/{REPO}/commits/{branch_head}")
        changed = previous.get("files", [])
        prior_content = gh(f"{API}/repos/{REPO}/contents/{CATALOG}?ref={branch_head}")
        if (not previous.get("commit", {}).get("verification", {}).get("verified")
                or [parent["sha"] for parent in previous.get("parents", [])] != [base]
                or [file["filename"] for file in changed] != [str(CATALOG)]
                or base64.b64decode(prior_content["content"]).decode() != bumped):
            raise ValueError("existing branch does not match intended signed hotfix")
    pr = gh(f"{API}/repos/{REPO}/pulls", "POST", {"title": title, "body": body, "head": branch, "base": "main"})
    labels = ["security"] + ([KEV_LABEL] if KEV_LABEL in label_names(issue) else [])
    gh(f"{API}/repos/{REPO}/issues/{pr['number']}/labels", "POST", {"labels": labels})
    print(f"opened reviewed hotfix PR #{pr['number']} for {cve}")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    if not TOKEN or not REPO:
        sys.exit("GH_TOKEN and GITHUB_REPOSITORY required")

    pins = parse_catalog(CATALOG.read_text())
    acted = 0
    for issue in actionable_issues():
        cve = TITLE_RE.match(issue["title"]).group(1)
        doc = osv_doc(cve)
        if doc is None:
            continue
        fixed_map = osv_fixed_versions(doc)
        hits = [(m, candidate) for m in fixed_map if m in pins
                if (candidate := fixed_candidate(doc, cve, m, pins[m][1])) is not None]
        unpinned = [m for m in fixed_map if m not in pins]
        if not hits:
            note = "no fixed version in OSV yet" if not fixed_map else (
                f"fix exists ({', '.join(f'{m} → {v}' for m, v in fixed_map.items())}) but the "
                f"module is BOM-managed/transitive — no catalog line to bump; needs a human "
                f"platform decision" if unpinned else "no confirmed exact-version candidate for the current pin")
            print(f"{cve} (#{issue['number']}): {note}")
            if fixed_map and unpinned and not args.dry_run:
                marker = "<!-- vex-hotfix:manual-platform-review -->"
                comments = gh(f"{API}/repos/{REPO}/issues/{issue['number']}/comments?per_page=100")
                if not any(marker in c.get("body", "") for c in comments):
                    gh(f"{API}/repos/{REPO}/issues/{issue['number']}/comments", "POST", {
                        "body": f"{marker}\nA possible upstream fix requires manual platform/dependency review. No automatic PR opened."})
            continue
        for module, fixed in hits:
            alias, pinned = pins[module]
            try:
                open_hotfix_pr(cve, issue, module, alias, pinned, fixed, args.dry_run)
                acted += 1
            except (urllib.error.URLError, KeyError, ValueError) as e:
                print(f"::warning::{cve}: hotfix PR failed ({type(e).__name__}) — issue stays open for a human")
    print(f"vex-hotfix: {acted} hotfix PR(s) opened/reused")
    return 0


if __name__ == "__main__":
    sys.exit(main())
