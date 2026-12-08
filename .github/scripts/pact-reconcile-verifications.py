#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Find pacts a provider has not verified, and dispatch that provider's verification.
#
# WHY THIS EXISTS
#   A provider only ever verified a consumer's pact when the PROVIDER itself next
#   happened to build. Nothing connected the two. Measured on 2026-08-01:
#
#     15:08  openbank-lending-service publishes a pact for 9052f5f1
#     15:43, 16:45, 17:24, 18:42  auto-deploy FAILS — lending UNVERIFIED, blocked
#                                 on openbank-ledger-service
#     20:09  ledger finally verifies it, on a build of its own that had nothing to
#            do with lending
#
#   Five hours of red on a money-path service, and can-i-deploy was right every
#   time. 33 of the last 40 auto-deploy runs failed that way. It compounds with the
#   scoped main-push build: a push builds only the modules it can attribute the diff
#   to, so a lending-only change never rebuilds ledger. can-i-deploy classifies
#   UNVERIFIED as self-clearing — "the counterpart verifies minutes later" — which is
#   only true if something CAUSES the counterpart to verify. This is that something.
#
# WHY A RECONCILER AND NOT A BROKER WEBHOOK
#   The push version of this is a Pact Broker webhook, and it works — but it needs a
#   GitHub token stored IN the broker, and this broker is internet-facing
#   (https://pact.open-bank.tech, a documented ADR-0056 exception). That turns a
#   broker compromise into CI-execution capability, and it adds a credential whose
#   rotation nothing tracks.
#
#   Polling from CI needs NO new secret at all: the PACT_BROKER_* credentials already
#   exist for publish/can-i-deploy, and the dispatch uses the workflow's own
#   GITHUB_TOKEN, scoped by `permissions:` to `actions: write` for the length of one
#   job. Nothing outside GitHub ever holds a credential that can start a workflow.
#   The cost is latency — a poll interval instead of an instant push — against a
#   strand that ran for five hours, so minutes are not the constraint.
#
# HOW IT DECIDES
#   The integration list (which consumer talks to which provider) comes from the
#   COMMITTED pacts/*.json, not from the broker. That is deliberate: it is the set CI
#   actually cares about, it needs no extra endpoint, and a pact that exists only in
#   the broker is not something this repo can dispatch a build for anyway.
#
#   For each consumer→provider edge it asks the broker's matrix the same question
#   can-i-deploy asks — is the consumer's latest main version verified by the
#   provider's latest main version — and treats `unknown > 0` as "the provider owes a
#   verification". Two things are deliberately NOT dispatched:
#
#     A FAILED verification. Re-running a verification that failed on its merits just
#     burns a runner and hides a real contract break behind a retry loop — the #2549
#     failure shape.
#
#     A provider whose build CANNOT publish a verification result. A provider only
#     publishes to the broker from a `@PactBroker`-sourced verification test; a
#     `@PactFolder` one replays the committed pact from disk and never contacts the
#     broker at all. Eight of this fleet's seventeen providers are folder-only, so
#     dispatching them re-runs a build that cannot change the answer — every cycle,
#     forever. That is not hypothetical: the first live dispatch of this reconciler
#     went to openbank-kyc-service, which is folder-only, and would have repeated
#     every 30 minutes indefinitely. The check is `@PactBroker` in the provider's own
#     test sources, offline, from the repo.
#
#     A provider with NO main-branch version in the broker. This one nearly shipped:
#     the first live run reported five providers "owed", and four of them had simply
#     never published a version on main (`/pacticipants/<p>/branches/main/latest-version`
#     → 404). The matrix answers `unknown` for those exactly as it does for a real
#     strand, so dispatching on `unknown` alone would have re-dispatched those four on
#     EVERY cycle, forever, onto the six-runner pool this is supposed to stop starving
#     (#2039). auto-deploy already knows this state — "has no 'main'-tagged version yet
#     (new service, no pacts) — treating as deployable (ADR-0092)" — and this reports it
#     rather than acting on it, because a provider that has never published is a
#     different problem from one that is behind.
#
# Usage:
#   python3 .github/scripts/pact-reconcile-verifications.py            # report only
#   python3 .github/scripts/pact-reconcile-verifications.py --dispatch # and act
#   python3 .github/scripts/pact-reconcile-verifications.py --self-test

import argparse
import base64
import datetime
import hashlib
import json
import os
import pathlib
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import gatelib  # noqa: E402  — the shared gh-transient vocabulary lives here

PACTS = "pacts/*.json"
DEFAULT_BRANCH = "main"
# A cap exists so a broker outage answering `unknown` for everything cannot dispatch
# the whole fleet onto a six-runner pool (#2039). Whatever it drops is NAMED in the
# output — a silent cap reads as "nothing else needed doing", which is the one thing
# it must never be mistaken for.
DEFAULT_MAX_DISPATCH = 8

# Enough of a broker error body to name the rejected selector; not enough to paste a page of HTML.
HTTP_ERROR_DETAIL_CHARS = 400

# Run names are queryable in the workflow-runs API; workflow_dispatch inputs are not.
RUN_NAME_PREFIX = "pact-verify:"
HISTORY_START = "2026-09-25T00:00:00Z"
HISTORY_PAGE_SIZE = 100
HISTORY_MAX_PAGES = 20
# GitHub serves at most 1000 results per filtered list query: page 11 answers
# `total_count: 0` with no runs. Windows are bisected by time to stay under it.
HISTORY_QUERY_CAP = 1000
RUN_NAME = re.compile(r"^pact-verify:(openbank-[a-z0-9-]+):([0-9a-f]{64}|manual):(auto|manual)$")


def redact_origin(url: str) -> str:
    """Path plus query, never the host.

    PACT_BROKER_URL is a secret here (the broker has no public ingress), and CI logs on a public
    repository are readable by anyone. The host is also the one part of the URL that a selector
    rejection is never about: a broker 400 on /matrix is about the q[] terms, which live in the
    query. So the diagnosable half is safe to print and the unsafe half carries no information.
    """
    split = urllib.parse.urlsplit(url)
    return urllib.parse.urlunsplit(("", "", split.path, split.query, ""))


def broker_error_message(reason, url: str, detail: str) -> str:
    """What the caller's ::warning:: line says when the broker rejects a query.

    Must name the SUBJECT (the path and the selectors) and must not name the HOST. The self-test
    exercises this function rather than re-deriving the string, so a change to either half is
    caught here instead of in a CI log two days later.
    """
    if len(detail) > HTTP_ERROR_DETAIL_CHARS:
        detail = detail[:HTTP_ERROR_DETAIL_CHARS] + "\u2026"
    return f"{reason} for {redact_origin(url)}" + (f" \u2014 {detail}" if detail else "")


PACTICIPANT_NOT_FOUND = re.compile(r"Pacticipant (\S+?) not found")


def missing_pacticipant(error: Exception, consumer: str, provider: str) -> str | None:
    """Which side of the edge the broker says does not exist, or None if that is not the error.

    #9776. The broker answers a matrix query for a pacticipant that has never published anything
    with HTTP 400 and `{"errors":["Pacticipant <name> not found"]}`. That is not a broker failure
    and not a stranded pact: it is the same "never published" state `has_branch_version` already
    classifies, reached one call earlier. Counting it as an error left the edge permanently
    unevaluated and indistinguishable from an outage — two days of runs could not say why, and
    after #9818 printed the body the answer was this sentence.

    Deliberately narrow. Only a 400/404, only this exact sentence, and only when the named
    pacticipant is EXACTLY one side of this edge — a name that merely contains the provider's
    name, or a "not found" about something else, stays an error. Anything wider would let a real
    broker fault be quietly reclassified as a benign state, which is the one direction this
    reconciler must never drift.
    """
    if not isinstance(error, urllib.error.HTTPError) or error.code not in (400, 404):
        return None
    for name in PACTICIPANT_NOT_FOUND.findall(str(error)):
        name = name.strip('"\',')
        if name in (consumer, provider):
            return name
    return None


def http_json(url, user, password, timeout=30):
    req = urllib.request.Request(url)
    if user:
        token = base64.b64encode(f"{user}:{password}".encode()).decode()
        req.add_header("Authorization", f"Basic {token}")
    req.add_header("Accept", "application/hal+json")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        # `HTTPError.__str__` renders as "HTTP Error 400: Bad Request" and nothing else, so the
        # caller's warning named a status and no subject — which is why #9776 sat unactionable for
        # two days. The broker DOES say which selector it rejected, in the response body; re-raise
        # with the body and the redacted path/query attached so the warning identifies the edge.
        try:
            detail = e.read().decode("utf-8", "replace").strip()
        except OSError:
            detail = ""
        raise urllib.error.HTTPError(
            e.url, e.code, broker_error_message(e.reason, url, detail), e.headers, None,
        ) from None


def integrations(root: pathlib.Path):
    """Consumer→provider edges, from the committed pacts. Sorted, deduped."""
    edges = set()
    for f in sorted(root.glob(PACTS)):
        try:
            doc = json.loads(f.read_text())
        except json.JSONDecodeError as e:
            sys.stderr.write(f"::warning::{f.name}: not valid JSON ({e}) — skipped\n")
            continue
        c = ((doc.get("consumer") or {}).get("name") or "").strip()
        p = ((doc.get("provider") or {}).get("name") or "").strip()
        if c and p:
            edges.add((c, p))
    return sorted(edges)


def can_publish_verification(root: pathlib.Path, provider: str) -> bool:
    """True if the provider has a broker-sourced test selected by providerPactTest.

    A `@PactFolder` test replays the committed pact from disk and never contacts the
    broker, so no amount of building that provider will ever publish a verification
    result. A @PactBroker class with the wrong filename is equally inert: the Gradle
    providerPactTest source set selects *ProviderVerificationTest.kt. Lending had a
    broker annotation on *PactBrokerProviderTest.kt and seven 30-minute dispatches
    rebuilt the service before the contract job reported no providerPactTest (#10787).
    Dispatch only when the broker class is discoverable by that same convention.
    """
    tests = root / provider / "src" / "test"
    if not tests.is_dir():
        return False
    for f in tests.rglob("*.kt"):
        if not f.name.endswith("ProviderVerificationTest.kt"):
            continue
        try:
            src = f.read_text(errors="replace")
        except OSError:
            continue
        if "@Provider" in src and "@PactBroker" in src:
            return True
    return False


def has_branch_version(broker, pacticipant, user, password, branch=DEFAULT_BRANCH):
    """True if the pacticipant has ever published a version on `branch`.

    An `unknown` matrix verdict means "no verification result", which is the same answer
    whether the provider is BEHIND or has simply never published. Only this call tells
    the two apart — see the module header for what happened without it.
    """
    url = f"{broker.rstrip('/')}/pacticipants/{urllib.parse.quote(pacticipant)}/branches/{urllib.parse.quote(branch)}/latest-version"
    try:
        http_json(url, user, password)
        return True
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return False
        raise


def matrix_summary(broker, consumer, provider, user, password, branch=DEFAULT_BRANCH):
    """The same question can-i-deploy asks: is the consumer's latest verified by the provider's?"""
    q = [
        ("q[][pacticipant]", consumer), ("q[][latest]", "true"), ("q[][branch]", branch),
        ("q[][pacticipant]", provider), ("q[][latest]", "true"), ("q[][branch]", branch),
        ("latestby", "cvpv"),
    ]
    url = f"{broker.rstrip('/')}/matrix?" + urllib.parse.urlencode(q)
    return http_json(url, user, password).get("summary") or {}


def dispatch(repo, workflow, ref, service, key, token):
    url = f"https://api.github.com/repos/{repo}/actions/workflows/{workflow}/dispatches"
    body = json.dumps({"ref": ref, "inputs": {"service": service, "reconcile_key": key}}).encode()
    req = urllib.request.Request(url, data=body, method="POST")
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("X-GitHub-Api-Version", "2022-11-28")
    req.add_header("Content-Type", "application/json")
    req.add_header("Authorization", f"Bearer {token}")
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.status


def verification_key(root: pathlib.Path, provider: str, consumers: list[str], broker: str, user: str, password: str, branch: str, fetch=None, tree_oid=None) -> str:
    """Hash the inputs whose changes can make a failed provider run worth retrying.

    Git tree IDs avoid reading entire services on every tick and do not change for
    unrelated main commits. The broker pact CONTENT matters, not its consumer app
    version: Pact inherits verification for identical content republished by a new
    consumer version. Missing evidence is an error, not a reason to send a build.
    """
    fetch = fetch or http_json
    tree_oid = tree_oid or (lambda worktree, path: subprocess.check_output(
        ["git", "rev-parse", f"HEAD:{path}"], cwd=worktree, text=True,
    ).strip())
    shared = sorted(p.name for p in root.glob("openbank-libs*") if p.is_dir())
    paths = [provider, *shared, "build-logic", "gradle", "settings.gradle.kts",
             "build.gradle.kts", "gradle.properties", ".github/workflows/verify-provider.yml",
             ".github/workflows/_service-ci-push-lane.yml",
             ".github/workflows/_service-ci-contract.yml"]
    digest = hashlib.sha256()
    for path in paths:
        if not (root / path).exists():
            continue
        oid = tree_oid(root, path)
        digest.update(f"git:{path}:{oid}\n".encode())
    selected = set(consumers)
    pact_count = 0
    for path in sorted((root / "pacts").glob("*.json")):
        doc = json.loads(path.read_text())
        if ((doc.get("provider") or {}).get("name") == provider
                and (doc.get("consumer") or {}).get("name") in selected):
            digest.update(f"pact:{path.name}:".encode())
            digest.update(hashlib.sha256(path.read_bytes()).hexdigest().encode())
            digest.update(b"\n")
            pact_count += 1
    if pact_count < len(selected):
        raise ValueError(f"{provider}: missing committed pact for an owed consumer")
    for consumer in sorted(selected):
        url = (f"{broker.rstrip('/')}/pacticipants/{urllib.parse.quote(consumer)}"
               f"/branches/{urllib.parse.quote(branch)}/latest-version")
        version = fetch(url, user, password).get("number")
        if not isinstance(version, str) or not version:
            raise ValueError(f"{consumer}: latest {branch} broker version has no number")
        # The latest PACT on the branch, not the pact of the latest VERSION. A consumer
        # that is also a provider gets a new main version every time its own
        # verification publishes, and that version carries no pact: 2026-11-13,
        # `/version/<sha>` answered 404 for transaction-service -> swift-service and
        # aborted admission for the whole fleet.
        pact_url = (f"{broker.rstrip('/')}/pacts/provider/{urllib.parse.quote(provider)}"
                    f"/consumer/{urllib.parse.quote(consumer)}"
                    f"/branch/{urllib.parse.quote(branch)}/latest")
        try:
            pact = fetch(pact_url, user, password)
        except urllib.error.HTTPError as e:
            if e.code == 404:
                err = BranchPactAbsent(f"{consumer} -> {provider}: no pact on {branch} in the broker")
                err.consumer = consumer
                raise err from e
            raise
        if ((pact.get("consumer") or {}).get("name") != consumer
                or (pact.get("provider") or {}).get("name") != provider
                or not ("interactions" in pact or "messages" in pact)):
            raise ValueError(f"{consumer} -> {provider}: broker pact content is incomplete")
        contract = {name: pact[name] for name in
                    ("consumer", "provider", "interactions", "messages", "metadata", "pluginData")
                    if name in pact}
        content = json.dumps(contract, sort_keys=True, separators=(",", ":")).encode()
        digest.update(f"broker-pact:{consumer}:".encode())
        digest.update(hashlib.sha256(content).hexdigest().encode())
        digest.update(b"\n")
    return digest.hexdigest()


def github_json(url: str, token: str) -> dict:
    req = urllib.request.Request(url)
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("X-GitHub-Api-Version", "2022-11-28")
    req.add_header("Authorization", f"Bearer {token}")
    with urllib.request.urlopen(req, timeout=30) as response:
        return json.loads(response.read().decode())


def _history_url(repo: str, workflow: str, created: str, page: int) -> str:
    query = urllib.parse.urlencode({
        "event": "workflow_dispatch", "created": created,
        "per_page": HISTORY_PAGE_SIZE, "page": page,
    })
    return f"https://api.github.com/repos/{repo}/actions/workflows/{workflow}/runs?{query}"


class BranchPactAbsent(ValueError):
    """The broker holds no pact for this consumer on the branch — nothing to verify."""


def complete_run_history(repo: str, workflow: str, token: str, fetch=None, now=None) -> list[dict]:
    return _scan_run_history(repo, workflow, token, fetch, now)


def _ts(moment: datetime.datetime) -> str:
    return moment.strftime("%Y-%m-%dT%H:%M:%SZ")


def _parse_ts(text: str) -> datetime.datetime:
    return datetime.datetime.strptime(text, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=datetime.timezone.utc)


class _SliceTooLarge(Exception):
    """One `created` range holds more runs than GitHub will page through."""


def _scan_slice(repo, workflow, token, fetch, window) -> list[dict]:
    """Every run in one `created` range, which must hold <= HISTORY_QUERY_CAP runs."""
    runs = []
    first_count = None
    first_ids = None
    for page in range(1, HISTORY_QUERY_CAP // HISTORY_PAGE_SIZE + 1):
        url = _history_url(repo, workflow, window, page)
        doc = fetch(url, token)
        count, batch = doc.get("total_count"), doc.get("workflow_runs")
        if not isinstance(count, int) or not isinstance(batch, list):
            raise TypeError("incomplete Actions run-history response")
        ids = [r.get("id") for r in batch if isinstance(r, dict)]
        if len(ids) != len(batch) or any(not isinstance(i, int) for i in ids):
            raise TypeError("Actions run history has missing run IDs")
        if first_count is None:
            if count > HISTORY_QUERY_CAP:
                raise _SliceTooLarge(count)
            first_count, first_ids = count, ids
        elif count != first_count:
            raise ValueError("Actions run count changed during pagination")
        runs.extend(batch)
        if len(runs) >= count:
            if len(runs) != count or len({r["id"] for r in runs}) != count:
                raise ValueError("Actions run-history pages overlap or omit runs")
            if page > 1:
                fresh = fetch(_history_url(repo, workflow, window, 1), token)
                fresh_runs = fresh.get("workflow_runs")
                if (fresh.get("total_count") != first_count or not isinstance(fresh_runs, list)
                        or [r.get("id") for r in fresh_runs] != first_ids):
                    raise ValueError("Actions first page changed during pagination")
            return runs
        if not batch:
            raise ValueError("Actions run-history pagination ended early")
    raise ValueError("Actions run-history pagination ended early")


def _scan_run_history(repo: str, workflow: str, token: str, fetch=None, now=None) -> list[dict]:
    """Fetch every run in the migration window, or refuse to decide.

    The hard cap (HISTORY_MAX_PAGES pages of runs in total) limits API work during a
    storm. Exceeding it pauses automated dispatch and leaves the broker debt visible;
    it must not silently forget a failure.

    The paged scan is pinned to `created <= cutoff`. Unpinned, any run dispatched
    while ~10 pages were read shifted page 1 and aborted the scan: 5 of 8 scheduled
    runs on 2026-10-31 dispatched nothing for exactly that reason. Runs created after
    the cutoff are read afterwards as one bounded tail page, so none is missed.

    GitHub answers at most HISTORY_QUERY_CAP results per filtered query; past that,
    page 11 says `total_count: 0` with no runs. So the window is bisected by `created`
    until every slice fits. Measured 2026-11-14: the window reached 1002 runs at
    06:19Z and every reconcile after it failed "run count changed during pagination"
    with nothing created at all; that message was the cap, not a concurrent run.
    """
    fetch = fetch or github_json
    cutoff_at = (now or datetime.datetime.now(datetime.timezone.utc)).replace(microsecond=0)
    cutoff = _ts(cutoff_at)
    second = datetime.timedelta(seconds=1)
    pending = [(_parse_ts(HISTORY_START), cutoff_at)]
    runs = []
    while pending:
        start, end = pending.pop()
        try:
            runs.extend(_scan_slice(repo, workflow, token, fetch, f"{_ts(start)}..{_ts(end)}"))
        except _SliceTooLarge as e:
            if e.args[0] > HISTORY_PAGE_SIZE * HISTORY_MAX_PAGES:
                raise ValueError(f"Actions run history exceeds {HISTORY_MAX_PAGES} pages") from None
            if end <= start:
                raise ValueError(f"{e} Actions runs created within one second") from None
            # `a..b` is inclusive at both ends, so the halves must not share a second.
            mid = (start + (end - start) / 2).replace(microsecond=0)
            pending += [(start, mid), (mid + second, end)]
            continue
        if len(runs) > HISTORY_PAGE_SIZE * HISTORY_MAX_PAGES:
            raise ValueError(f"Actions run history exceeds {HISTORY_MAX_PAGES} pages")
    if len({r["id"] for r in runs}) != len(runs):
        raise ValueError("Actions run-history slices overlap")
    runs.sort(key=lambda r: r["id"], reverse=True)
    tail = fetch(_history_url(repo, workflow, f">{cutoff}", 1), token)
    tail_count, tail_runs = tail.get("total_count"), tail.get("workflow_runs")
    if not isinstance(tail_count, int) or not isinstance(tail_runs, list):
        raise TypeError("incomplete Actions run-history tail response")
    if tail_count > HISTORY_PAGE_SIZE or len(tail_runs) != tail_count:
        raise ValueError("Actions runs created during the scan exceed one page")
    tail_ids = [r.get("id") for r in tail_runs if isinstance(r, dict)]
    if (len(tail_ids) != len(tail_runs) or any(not isinstance(i, int) for i in tail_ids)
            or len(set(tail_ids)) != len(tail_ids) or set(tail_ids) & {r["id"] for r in runs}):
        raise ValueError("Actions run-history tail overlaps the pinned window")
    return tail_runs + runs


# A shifting index is a READ failure, not a finding: GitHub's filtered run index can add a
# run inside an already-pinned window between two page reads (runs become visible late).
# Measured 2026-11-09..14: every red tick of this reconciler that got past the broker step
# was this message, so the reconciler stayed red while having nothing to report. Re-scan a
# bounded number of times; only a history that is still moving after that is refused.
HISTORY_SCAN_ATTEMPTS = 3
HISTORY_RESCAN_SECONDS = 20


def stable_run_history(repo: str, workflow: str, token: str, fetch=None, now=None,
                       sleep=None, attempts: int = HISTORY_SCAN_ATTEMPTS) -> list[dict]:
    """complete_run_history, re-scanned when the index moved mid-read; otherwise unchanged."""
    import time
    sleep = sleep or time.sleep
    for attempt in range(1, attempts + 1):
        try:
            return complete_run_history(repo, workflow, token, fetch=fetch, now=now)
        except ValueError as e:
            if "changed during pagination" not in str(e) or attempt == attempts:
                raise
            sys.stderr.write(f"::notice::run history moved during scan ({e}); re-scan {attempt + 1}/{attempts}\n")
            sleep(HISTORY_RESCAN_SECONDS)
    raise AssertionError("unreachable")


def admit_provider(provider: str, key: str, runs: list[dict]) -> tuple[bool, str]:
    """Admit one new run only when complete history proves no same-input attempt exists."""
    named_dates = [r.get("created_at") for r in runs if RUN_NAME.fullmatch(str(r.get("display_title", "")))]
    first_named_at = min(named_dates) if named_dates else None
    for run in runs:
        title = run.get("display_title")
        created = run.get("created_at")
        status = run.get("status")
        conclusion = run.get("conclusion")
        link = run.get("html_url")
        if not all(isinstance(x, str) and x for x in (title, created, status, link)):
            return False, "malformed Actions run evidence"
        if status == "completed" and not isinstance(conclusion, str):
            return False, f"terminal Actions run has no conclusion: {link}"
        match = RUN_NAME.fullmatch(title)
        if match:
            seen_provider, seen_key, origin = match.groups()
            if seen_provider != provider:
                continue
            if status != "completed":
                return False, f"{provider}: verification already {status}: {link}"
            if origin == "auto" and seen_key == key:
                return False, f"{provider}: unchanged inputs already attempted ({conclusion}): {link}"
        elif title == "Verify one provider":
            # Legacy run-list entries have inputs=null and cannot be attributed. A
            # live one may still be this provider; stop until it reaches terminal.
            if status != "completed":
                return False, f"unattributed legacy verification still {status}: {link}"
            if first_named_at is not None and created > first_named_at:
                return False, f"unattributed verification after migration marker: {link}"
        else:
            return False, f"unrecognized verification run title: {link}"
    return True, "no matching active or terminal attempt"


def _defer(provider: str, message: str, deferred: list) -> bool:
    """Is this dispatch failure a TRANSIENT GitHub answer rather than a real one?

    A rate-limited or transport-failed dispatch is a **debt**, not a defect: the
    provider still owes the verification, the next scheduled run re-derives the same
    `todo` set from the broker, and nothing about the repo needs changing. Failing the
    run for it turns a quota window into a red reconcile — measured 2026-09-11/12,
    **11 of the last 60 scheduled runs** failed and EVERY one was
    `API rate limit exceeded for installation ... (HTTP 403)` on the dispatch POST,
    while the reconcile logic itself was correct in all 11. That red is worse than
    noise: this workflow is one of the few things watching for a stranded pact, so a
    failure nobody can act on is how a real strand stops being visible.

    The distinction is NOT re-derived here. `gatelib.is_gh_transient` compiles the
    shared vocabulary in `gh-transient-patterns.txt`, whose whole point is that four
    independent copies of this question drifted apart; its measured property is zero
    over-retries across 11 terminal messages (404/422/401/`Resource not accessible by
    integration`), so a genuinely broken dispatch — missing workflow, bad ref, token
    without `actions: write` — still fails this run, loudly.
    """
    if gatelib.is_gh_transient(message):
        sys.stderr.write(f"::warning::dispatch for {provider} deferred (transient): {message}\n")
        deferred.append(provider)
        return True
    return False


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--broker", default=os.environ.get("PACT_BROKER_URL", ""))
    ap.add_argument("--branch", default=DEFAULT_BRANCH)
    ap.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""))
    ap.add_argument("--workflow", default="verify-provider.yml")
    ap.add_argument("--dispatch", action="store_true", help="actually dispatch (default: report only)")
    ap.add_argument("--max-dispatch", type=int, default=DEFAULT_MAX_DISPATCH)
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()

    if args.self_test:
        return self_test()

    root = pathlib.Path(args.root).resolve()
    edges = integrations(root)
    if not edges:
        sys.stderr.write(
            "::error::no consumer/provider edges found in pacts/*.json — refusing to report "
            "success. With an empty edge set this reconciler would do nothing and look "
            "identical to a run where nothing needed doing.\n"
        )
        return 2

    if not args.broker:
        sys.stderr.write("::error::PACT_BROKER_URL is not set\n")
        return 2
    user = os.environ.get("PACT_BROKER_USERNAME", "")
    password = os.environ.get("PACT_BROKER_PASSWORD", "")

    owed, failing, unpublished, cannot_publish, errors = {}, [], {}, {}, 0
    consumer_unpublished = []
    branch_cache = {}
    for consumer, provider in edges:
        try:
            s = matrix_summary(args.broker, consumer, provider, user, password, args.branch)
        except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, ValueError) as e:
            missing = missing_pacticipant(e, consumer, provider)
            if missing == provider:
                # Never published at all: the same state as "no main version", one call earlier.
                branch_cache[provider] = False
                unpublished.setdefault(provider, []).append(consumer)
                continue
            if missing == consumer:
                # The consumer's pact was never published, so there is nothing for the provider
                # to verify and nothing this reconciler could dispatch to change that.
                consumer_unpublished.append(f"{consumer} -> {provider}")
                continue
            # Do NOT treat an unreachable broker as "needs verification": that would
            # dispatch the fleet on an outage. Count it and surface it instead.
            sys.stderr.write(f"::warning::{consumer} -> {provider}: broker query failed: {e}\n")
            errors += 1
            continue
        unknown, failed = int(s.get("unknown") or 0), int(s.get("failed") or 0)
        if failed:
            failing.append(f"{consumer} -> {provider}")
        elif unknown:
            if provider not in branch_cache:
                try:
                    branch_cache[provider] = has_branch_version(
                        args.broker, provider, user, password, args.branch
                    )
                except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError) as e:
                    sys.stderr.write(
                        f"::warning::{provider}: could not check for a {args.branch} version: {e}"
                        f" — NOT dispatching, since it cannot be told apart from never-published\n"
                    )
                    branch_cache[provider] = False
                    errors += 1
            if not branch_cache[provider]:
                unpublished.setdefault(provider, []).append(consumer)
            elif not can_publish_verification(root, provider):
                cannot_publish.setdefault(provider, []).append(consumer)
            else:
                owed.setdefault(provider, []).append(consumer)

    print(f"{len(edges)} integration(s) checked against Pact Broker")
    if errors:
        print(f"  {errors} could not be queried (see warnings above) — NOT counted as owed")
    for pair in failing:
        print(f"  FAILED verification, not dispatching (a retry cannot fix a real break): {pair}")
    for p in sorted(cannot_publish):
        print(
            f"  CANNOT PUBLISH, not dispatching: {p} has only a @PactFolder verification "
            f"test, which replays the committed pact from disk and never contacts the "
            f"broker — building it cannot publish a result, so its consumers "
            f"({', '.join(sorted(cannot_publish[p]))}) would stay unverified and this "
            f"would re-dispatch every cycle. It needs the @PactBroker half."
        )
    for pair in consumer_unpublished:
        print(
            f"  CONSUMER NEVER PUBLISHED, not dispatching: {pair} — the broker has no such "
            f"consumer pacticipant, so no pact exists for the provider to verify. The committed "
            f"pact file is not on the broker yet."
        )
    for p in sorted(unpublished):
        print(
            f"  NO {args.branch} VERSION, not dispatching: {p} has never published a version "
            f"on {args.branch}, so its consumers ({', '.join(sorted(unpublished[p]))}) read as "
            f"unverified for a different reason. Building it would not change that."
        )
    if not owed:
        print("  every provider has verified its consumers' latest pacts — nothing to do")
        return 1 if errors and not args.dispatch else 0

    providers = sorted(owed)
    for p in providers:
        print(f"  OWED  {p}  <- {', '.join(sorted(owed[p]))}")

    if not args.dispatch:
        print("\n(report only — owed providers listed above; Actions history admission was not run)")
        return 0

    token = os.environ.get("GITHUB_TOKEN", "")
    if not token or not args.repo:
        sys.stderr.write("::error::--dispatch needs GITHUB_TOKEN and GITHUB_REPOSITORY\n")
        return 2

    try:
        # Complete every evidence check BEFORE the first POST. A partial history or
        # broker answer must not permit a subset of the fleet to escape admission.
        keys = {}
        for p in providers:
            while owed[p]:
                try:
                    keys[p] = verification_key(root, p, owed[p], args.broker, user, password, args.branch)
                    break
                except BranchPactAbsent as e:
                    # Not a broker fault, and not something building the provider could
                    # fix. Only THAT consumer is held — by name, every run — and the
                    # provider is still admitted for the consumers that do have a pact.
                    print(f"::warning::HELD {e}; dispatch cannot help until the consumer "
                          f"publishes this pact on {args.branch}")
                    owed[p] = [c for c in owed[p] if c != e.consumer]
        providers = [p for p in providers if p in keys]
        runs = stable_run_history(args.repo, args.workflow, token)
    except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError,
            OSError, subprocess.CalledProcessError, TypeError, ValueError) as e:
        sys.stderr.write(f"::error::verification admission evidence incomplete: {e} — no dispatch\n")
        return 2

    eligible = []
    for p in providers:
        allowed, reason = admit_provider(p, keys[p], runs)
        if allowed:
            eligible.append(p)
        else:
            print(f"  HELD  {reason}; broker verification remains owed")

    todo = eligible[: args.max_dispatch]
    if len(eligible) > len(todo):
        dropped = eligible[args.max_dispatch:]
        print(
            f"::warning::capped at {args.max_dispatch} dispatches this run; NOT dispatched "
            f"and still owed: {', '.join(dropped)} — they will be picked up next run"
        )

    bad = 0
    deferred = []
    for p in todo:
        try:
            status = dispatch(args.repo, args.workflow, args.branch, p, keys[p], token)
            print(f"  dispatched {args.workflow} for {p} (HTTP {status})")
        except urllib.error.HTTPError as e:
            msg = f"HTTP {e.code} {e.read()[:200]!r}"
            if _defer(p, msg, deferred):
                continue
            sys.stderr.write(f"::error::dispatch for {p} failed: {msg}\n")
            bad += 1
        except (urllib.error.URLError, TimeoutError) as e:
            if _defer(p, str(e), deferred):
                continue
            sys.stderr.write(f"::error::dispatch for {p} failed: {e}\n")
            bad += 1
    if deferred:
        # Named, never silent: an unnamed deferral reads as "nothing else needed doing",
        # the same mistake the --max-dispatch cap is written to avoid.
        print(
            f"::warning::dispatch deferred for {len(deferred)} provider(s) on a transient "
            f"GitHub answer; still owed and picked up next run (~30 min): "
            f"{', '.join(deferred)}"
        )
    return 1 if bad else 0


# ---------------------------------------------------------------------------
# Self-test: every branch of the decision, on synthetic summaries. No broker.
# ---------------------------------------------------------------------------
def self_test() -> int:
    # (summary, provider_has_main_branch, expect_owed, expect_failing, why)
    # `can_publish` is exercised separately below against the real repo, because it is a
    # filesystem fact rather than a branch of this arithmetic.
    cases = [
        ({"deployable": True, "success": 1, "failed": 0, "unknown": 0}, True, False, False, "verified"),
        ({"deployable": None, "success": 0, "failed": 0, "unknown": 1}, True, True, False, "unverified, provider publishes"),
        # The case that nearly shipped: identical summary, but the provider has never
        # published on main. Dispatching it re-fires every cycle forever and changes
        # nothing — six providers in this fleet are in exactly that state today.
        ({"deployable": None, "success": 0, "failed": 0, "unknown": 1}, False, False, False, "unverified, provider never published"),
        ({"deployable": False, "success": 0, "failed": 1, "unknown": 0}, True, False, True, "failed"),
        ({"deployable": False, "success": 0, "failed": 1, "unknown": 1}, True, False, True, "failed wins over unknown"),
        ({}, True, False, False, "empty summary is not 'owed'"),
    ]
    bad = []
    for s, has_branch, want_owed, want_failing, why in cases:
        unknown, failed = int(s.get("unknown") or 0), int(s.get("failed") or 0)
        is_failing = bool(failed)
        is_owed = bool(unknown) and not failed and has_branch
        mark = "ok " if (is_owed, is_failing) == (want_owed, want_failing) else "BAD"
        print(f"  {mark} {why:38s} owed={is_owed} failing={is_failing}")
        if (is_owed, is_failing) != (want_owed, want_failing):
            bad.append(why)

    # The edge list must come out of the real pacts, and must not be empty — an empty
    # one is the shape in which this reconciler silently does nothing forever.
    root = pathlib.Path(".").resolve()
    edges = integrations(root)
    print(f"  {'ok ' if edges else 'BAD'} edge list from pacts/*.json: {len(edges)} edge(s)")
    if not edges:
        bad.append("edge list empty")

    # can_publish_verification in BOTH directions, against SYNTHETIC fixtures.
    #
    # This used to assert on the fleet's own population — that some provider could publish
    # and some could not. That caught what it was built to catch and then went red for the
    # right reason: #3232 added the @PactBroker half to all eight folder-only providers, so
    # the "some cannot" half became false by being FIXED. An assertion whose truth depends
    # on the fleet still having the defect is an assertion that must be edited every time
    # someone improves things, and editing it under time pressure is how it ends up deleted.
    # Fixtures do not have that problem: they test the function, not the estate.
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        tmpp = pathlib.Path(tmp)
        for name, filename, ann in (
            ("prov-broker", "TProviderVerificationTest.kt", "@PactBroker"),
            ("prov-broker-off-filter", "TPactBrokerProviderTest.kt", "@PactBroker"),
            ("prov-folder", "TProviderVerificationTest.kt", '@PactFolder("../pacts")'),
        ):
            d = tmpp / name / "src" / "test" / "kotlin"
            d.mkdir(parents=True)
            (d / filename).write_text(f'@Provider("x")\n{ann}\nclass T\n')
        (tmpp / "prov-none" / "src" / "test").mkdir(parents=True)
        checks = [
            ("prov-broker", True, "@PactBroker provider is publishable"),
            ("prov-broker-off-filter", False, "@PactBroker class outside providerPactTest is NOT publishable"),
            ("prov-folder", False, "@PactFolder-only provider is NOT publishable"),
            ("prov-none", False, "provider with no test at all is NOT publishable"),
            ("prov-missing", False, "provider directory that does not exist"),
        ]
        for name, want, why in checks:
            got = can_publish_verification(tmpp, name)
            mark = "ok " if got == want else "BAD"
            print(f"  {mark} {why:48s} -> {got}")
            if got != want:
                bad.append(why)

    # And a light fleet sanity check: if NOTHING in the real repo can publish, the function
    # is answering False for everything and no verification would ever be dispatched — which
    # looks exactly like a healthy fleet.
    providers = sorted({p for _, p in edges})
    pub = [p for p in providers if can_publish_verification(root, p)]
    print(f"  {'ok ' if pub else 'BAD'} providers in this repo that can publish: {len(pub)}/{len(providers)}")
    if not pub:
        bad.append("no provider in the repo can publish — the check answers False for everything")

    print("\nself-test: unchanged failed inputs never redispatch; new inputs and manual retry work")
    provider = "openbank-ledger-service"
    key_a, key_b = "a" * 64, "b" * 64
    def run(name, status="completed", conclusion="failure", when="2026-09-25T02:00:00Z"):
        return {"display_title": name, "status": status, "conclusion": conclusion,
                "created_at": when, "html_url": "https://github.com/example/repo/actions/runs/42",
                "id": 42}
    auto_a = run(f"{RUN_NAME_PREFIX}{provider}:{key_a}:auto")
    auto_b = run(f"{RUN_NAME_PREFIX}{provider}:{key_b}:auto")
    manual = run(f"{RUN_NAME_PREFIX}{provider}:manual:manual")
    legacy = run("Verify one provider", when="2026-09-25T01:00:00Z")
    admission_cases = [
        ([auto_a], key_a, False, "unchanged terminal failure is held"),
        ([auto_a], key_b, True, "new pact or provider inputs are eligible"),
        ([auto_a | {"status": "in_progress", "conclusion": None}], key_b, False,
         "active provider run blocks duplicate work even on changed inputs"),
        ([manual | {"status": "queued", "conclusion": None}], key_b, False,
         "explicit manual retry can run, but reconciler does not duplicate it"),
        ([manual], key_b, True, "finished manual retry does not poison a new auto fingerprint"),
        ([legacy, auto_b], key_a, True, "older unattributed terminal legacy run is tolerated"),
        ([legacy | {"status": "in_progress", "conclusion": None}], key_b, False,
         "active unattributed legacy run fails closed"),
        ([legacy | {"created_at": "2026-09-25T03:00:00Z"}, auto_b], key_a, False,
         "unattributed run after named migration marker fails closed"),
        ([auto_a | {"conclusion": None}], key_a, False,
         "terminal run without a conclusion fails closed"),
        ([auto_a | {"display_title": "unknown title"}], key_b, False,
         "unrecognized run metadata fails closed"),
    ]
    for history, queried_key, expected, why in admission_cases:
        got, _ = admit_provider(provider, queried_key, history)
        print(f"  {'ok ' if got == expected else 'BAD'} {why}")
        if got != expected:
            bad.append(why)

    # A new consumer app version with unchanged Pact CONTENT must not restart a
    # failed verification. Pact itself inherits results for identical content.
    consumer, sample_provider = edges[0]
    def broker_fixture(number, interaction="unchanged"):
        def answer(url, *_):
            if url.endswith("latest-version"):
                return {"number": number}
            return {"consumer": {"name": consumer}, "provider": {"name": sample_provider},
                    "interactions": [{"description": interaction}],
                    "_links": {"self": {"href": url}}}
        return answer
    key1 = verification_key(root, sample_provider, [consumer], "https://broker.example", "", "", "main", broker_fixture("1"))
    key1_again = verification_key(root, sample_provider, [consumer], "https://broker.example", "", "", "main", broker_fixture("1"))
    key2 = verification_key(root, sample_provider, [consumer], "https://broker.example", "", "", "main", broker_fixture("2"))
    key_changed = verification_key(root, sample_provider, [consumer], "https://broker.example", "", "", "main", broker_fixture("2", "new interaction"))
    stable_trees = lambda _root, path: path
    testing_fixed = lambda _root, path: path + ("-fixed" if path == "openbank-libs-testing" else "")
    shared_before = verification_key(root, sample_provider, [consumer], "https://broker.example", "", "", "main", broker_fixture("1"), stable_trees)
    shared_after = verification_key(root, sample_provider, [consumer], "https://broker.example", "", "", "main", broker_fixture("1"), testing_fixed)
    fingerprint_checks = [
        ("unchanged verification inputs produce the same key", key1 == key1_again),
        ("new app version with identical Pact content keeps the key", key1 == key2),
        ("changed broker Pact content changes the key", key1 != key_changed),
        ("shared testing code change resets a failed-run key", shared_before != shared_after),
    ]
    try:
        verification_key(root, sample_provider, [consumer], "https://broker.example", "", "", "main", broker_fixture(None))
    except ValueError:
        fingerprint_checks.append(("missing broker version fails closed", True))
    else:
        fingerprint_checks.append(("missing broker version fails closed", False))
    # 2026-11-13: the pact of the consumer's latest VERSION 404'd, because that version
    # was published by the consumer's own provider verification and carries no pact.
    asked = []
    def branch_pact_absent(url, *_):
        asked.append(url)
        if url.endswith("latest-version"):
            return {"number": "sha-without-pact"}
        raise urllib.error.HTTPError(url, 404, "Not Found", {}, None)
    try:
        verification_key(root, sample_provider, [consumer], "https://broker.example", "", "", "main", branch_pact_absent)
    except BranchPactAbsent as e:
        fingerprint_checks.append(("absent branch pact is a named per-consumer hold", e.consumer == consumer))
    else:
        fingerprint_checks.append(("absent branch pact is a named per-consumer hold", False))
    fingerprint_checks.append(("pact is read as branch-latest, not by version",
                               any(u.endswith("/branch/main/latest") for u in asked)
                               and not any("/version/" in u for u in asked)))
    def broker_down(url, *_):
        if url.endswith("latest-version"):
            return {"number": "1"}
        raise urllib.error.HTTPError(url, 503, "Unavailable", {}, None)
    try:
        verification_key(root, sample_provider, [consumer], "https://broker.example", "", "", "main", broker_down)
    except BranchPactAbsent:
        fingerprint_checks.append(("a broker 5xx is NOT a hold — it still fails closed", False))
    except urllib.error.HTTPError:
        fingerprint_checks.append(("a broker 5xx is NOT a hold — it still fails closed", True))
    for why, okay in fingerprint_checks:
        print(f"  {'ok ' if okay else 'BAD'} {why}")
        if not okay:
            bad.append(why)

    # The API count, not a short first page, defines complete history. Failure
    # here must stop every POST rather than treat a missing older failure as fresh.
    history_checks = []
    def created_of(url):
        return urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["created"][0]
    def history(fetch, tail_runs=()):
        # The pinned window answers from `fetch`; the post-cutoff tail from `tail_runs`.
        return complete_run_history("org/repo", "verify-provider.yml", "x", fetch=lambda url, token: (
            {"total_count": len(tail_runs), "workflow_runs": list(tail_runs)}
            if created_of(url).startswith(">") else fetch(url, token)))
    one_page = history( fetch=lambda *_: {
        "total_count": 1, "workflow_runs": [auto_a],
    })
    history_checks.append(("complete one-page history is accepted", len(one_page) == 1))
    page_one = [run(f"{RUN_NAME_PREFIX}{provider}:{key_a}:auto") | {"id": i}
                for i in range(1, HISTORY_PAGE_SIZE + 1)]
    def history_fixture(url, _token, second_count=101, second_id=101):
        page_number = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["page"][0]
        if page_number == "1":
            return {"total_count": 101, "workflow_runs": page_one.copy()}
        return {"total_count": second_count,
                "workflow_runs": [run(f"{RUN_NAME_PREFIX}{provider}:{key_a}:auto") | {"id": second_id}]}
    complete = history(
                                    fetch=history_fixture)
    history_checks.append(("two stable pages are accepted", len(complete) == 101))
    for why, fetcher in (
        ("run inserted between pages fails closed",
         lambda url, token: history_fixture(url, token, second_count=102)),
        ("overlapping pages fail closed",
         lambda url, token: history_fixture(url, token, second_id=100)),
    ):
        try:
            history( fetch=fetcher)
        except ValueError:
            history_checks.append((why, True))
        else:
            history_checks.append((why, False))
    # Index moved once, then settled: the re-scan answers instead of refusing (2026-11-14).
    scans = {"n": 0}
    def settles(url, token):
        if urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["page"] == ["1"]:
            scans["n"] += 1
        return history_fixture(url, token, second_count=102 if scans["n"] == 1 else 101)
    try:
        settled = stable_run_history("org/repo", "verify-provider.yml", "x", sleep=lambda _s: None,
            fetch=lambda url, token: ({"total_count": 0, "workflow_runs": []}
                                      if created_of(url).startswith(">") else settles(url, token)))
        history_checks.append(("index that moves once is re-scanned and accepted",
                               len(settled) == 101 and scans["n"] == 3))  # scan1 p1, scan2 p1 + fresh p1
    except ValueError:
        history_checks.append(("index that moves once is re-scanned and accepted", False))
    try:
        stable_run_history("org/repo", "verify-provider.yml", "x", sleep=lambda _s: None,
            fetch=lambda url, token: ({"total_count": 0, "workflow_runs": []}
                                      if created_of(url).startswith(">")
                                      else history_fixture(url, token, second_count=102)))
    except ValueError:
        history_checks.append(("index still moving after every re-scan fails closed", True))
    else:
        history_checks.append(("index still moving after every re-scan fails closed", False))
    first_page_reads = 0
    def shifted_first_page(url, token):
        nonlocal first_page_reads
        answer = history_fixture(url, token)
        if urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["page"] == ["1"]:
            first_page_reads += 1
            if first_page_reads % 2 == 0:  # shifts on EVERY rescan, not once
                answer["workflow_runs"][0] = answer["workflow_runs"][0] | {"id": 999}
        return answer
    try:
        history( fetch=shifted_first_page)
    except ValueError:
        history_checks.append(("first page changed during scan fails closed", True))
    else:
        history_checks.append(("first page changed during scan fails closed", False))
    try:
        history( fetch=lambda url, _token: {
            "total_count": 2,
            "workflow_runs": [auto_a] if urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["page"] == ["1"] else [],
        })
    except ValueError:
        history_checks.append(("missing second page fails closed", True))
    else:
        history_checks.append(("missing second page fails closed", False))
    try:
        history( fetch=lambda *_: {
            "total_count": HISTORY_PAGE_SIZE * HISTORY_MAX_PAGES + 1, "workflow_runs": [],
        })
    except ValueError:
        history_checks.append(("history beyond the hard cap fails closed", True))
    else:
        history_checks.append(("history beyond the hard cap fails closed", False))
    # 2026-10-31: 5 of 8 scheduled runs aborted on a page-1 shift caused by runs
    # dispatched mid-scan. The window is now pinned; those runs arrive in the tail.
    seen = []
    def recording(url, token):
        seen.append(created_of(url))
        return history_fixture(url, token)
    late = run(f"{RUN_NAME_PREFIX}{provider}:{key_a}:auto") | {"id": 5000}
    with_late = history(recording, tail_runs=[late])
    history_checks.append(("paged window is pinned to an upper bound",
                           bool(seen) and all(c.startswith(HISTORY_START + "..") for c in seen)))
    history_checks.append(("run dispatched mid-scan is read from the tail, not lost",
                           len(with_late) == 102 and with_late[0]["id"] == 5000))
    for why, tail_runs in (
        ("tail overlapping the window fails closed", [page_one[0]]),
        ("tail beyond one page fails closed",
         [late | {"id": 6000 + i} for i in range(HISTORY_PAGE_SIZE + 1)]),
    ):
        try:
            history(history_fixture, tail_runs=tail_runs)
        except ValueError:
            history_checks.append((why, True))
        else:
            history_checks.append((why, False))
    # 2026-11-14: the window passed 1000 runs and GitHub stops paging there — page 11
    # answers `total_count: 0`. A faithful model of that endpoint: real filtering by
    # `created`, real counts, and nothing beyond the 1000th result. One run per second,
    # so every bisection boundary lands ON a run and an inclusive-overlap bug shows.
    base = datetime.datetime(2026, 10, 1, tzinfo=datetime.timezone.utc)
    big = [run(f"{RUN_NAME_PREFIX}{provider}:{key_a}:auto",
               when=_ts(base + datetime.timedelta(seconds=i))) | {"id": 10_000 + i}
           for i in range(1002)]
    def github_like(url, _token):
        query = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
        lo, hi = query["created"][0].split("..")
        hits = sorted((r for r in big if lo <= r["created_at"] <= hi), key=lambda r: -r["id"])
        page = int(query["page"][0])
        if page * HISTORY_PAGE_SIZE > 1000:  # GitHub's limit, not our constant
            return {"total_count": 0, "workflow_runs": []}
        return {"total_count": len(hits),
                "workflow_runs": hits[(page - 1) * HISTORY_PAGE_SIZE: page * HISTORY_PAGE_SIZE]}
    try:
        past_cap = history(github_like)
    except ValueError:
        past_cap = []
    history_checks.append(("history past GitHub's 1000-result cap is read completely",
                           sorted(r["id"] for r in past_cap) == sorted(r["id"] for r in big)))
    try:
        history(lambda url, token: history_fixture(url, token, second_count=102))
    except ValueError:
        history_checks.append(("a count that really changes mid-slice still fails closed", True))
    else:
        history_checks.append(("a count that really changes mid-slice still fails closed", False))
    for why, okay in history_checks:
        print(f"  {'ok ' if okay else 'BAD'} {why}")
        if not okay:
            bad.append(why)

    # ---- The dispatch-failure classification (#9750).
    # The load-bearing asymmetry: a quota answer must DEFER (the debt survives to the next
    # run), a real answer must FAIL THIS RUN. Both directions are asserted, because a
    # classifier that defers everything makes this workflow green about a dispatch that can
    # never succeed — a token without `actions: write` would then strand pacts silently,
    # which is the exact failure this reconciler exists to make visible.
    print("\nself-test: dispatch-failure classification")
    dispatch_cases = [
        ("HTTP 403 b'{\"message\": \"API rate limit exceeded for installation ID 1.\"}'", True,
         "installation rate limit DEFERS — this was 11 of the last 60 scheduled runs"),
        ("You have exceeded a secondary rate limit. Please wait a few minutes.", True,
         "secondary rate limit DEFERS"),
        ("HTTP 502 b'Bad gateway'", True, "a 5xx DEFERS"),
        ("<urlopen error [Errno 104] Connection reset by peer>", True, "a transport failure DEFERS"),
        ("HTTP 404 b'{\"message\": \"Not Found\"}'", False,
         "a missing workflow FAILS — retrying cannot create verify-provider.yml"),
        ("HTTP 422 b'{\"message\": \"Reference does not exist\"}'", False,
         "a bad ref FAILS"),
        ("HTTP 403 b'{\"message\": \"Resource not accessible by integration\"}'", False,
         "a permission denial FAILS — the one message that must not read as quota"),
        ("HTTP 401 b'{\"message\": \"Bad credentials\"}'", False, "bad credentials FAIL"),
    ]
    for msg, want_defer, why in dispatch_cases:
        seen = []
        got = _defer("prov", msg, seen)
        okmark = "ok " if (got == want_defer and bool(seen) == want_defer) else "BAD"
        print(f"  {okmark} {why}")
        if okmark == "BAD":
            bad.append(why)

    # A broker rejection must NAME the edge it rejected. The old warning rendered
    # `HTTPError` directly, which is "HTTP Error 400: Bad Request" and nothing else — a status
    # with no subject, which is why #9776 could not be acted on for two days. Equally, the
    # message must not carry the broker HOST: PACT_BROKER_URL is a secret and these logs are
    # public. Both halves are asserted here, and the second is the one that regresses quietly.
    print("\nself-test: broker-error message is diagnosable and host-free")
    probe_url = "https://broker.internal.example/matrix?q[][pacticipant]=consumer-x&latestby=cvpv"
    rendered = broker_error_message(
        "Bad Request", probe_url, '{"error":"unknown pacticipant consumer-x"}',
    )
    checks = [
        ("names the path", "/matrix" in rendered),
        ("keeps the selector that was rejected", "q[][pacticipant]=consumer-x" in rendered),
        ("carries the broker's own reason", "unknown pacticipant" in rendered),
        ("does NOT leak the broker host", "broker.internal.example" not in rendered),
        ("does NOT leak the scheme", "https://" not in rendered),
    ]
    for why, okay in checks:
        print(f"  {'ok ' if okay else 'BAD'} {why}")
        if not okay:
            bad.append(why)

    # Truncation must be a bound, not a silent drop: a huge body still has to say it was cut.
    long_detail = "x" * (HTTP_ERROR_DETAIL_CHARS + 50)
    truncated = broker_error_message("Bad Request", probe_url, long_detail)
    trunc_ok = truncated.endswith("\u2026") and long_detail not in truncated
    print(f"  {'ok ' if trunc_ok else 'BAD'} a long body is truncated and marked as truncated")
    if not trunc_ok:
        bad.append("truncation")

    # #9776: "Pacticipant X not found" is never-published, not a broker failure — but ONLY for
    # this exact sentence about exactly one side of this edge.
    print("\nself-test: an unknown pacticipant is classified, anything else stays an error")
    def http_err(code, body):
        return urllib.error.HTTPError(
            "https://b/matrix", code, broker_error_message("Bad Request", "https://b/matrix?q", body), {}, None,
        )
    live = '{"errors":["Pacticipant openbank-case-coordinator-agent not found"]}'
    classify = [
        (http_err(400, live), "openbank-case-coordinator-agent",
         "the live #9776 answer names the PROVIDER as never published"),
        (http_err(400, '{"errors":["Pacticipant openbank-admin-ui not found"]}'), "openbank-admin-ui",
         "a missing CONSUMER is named as the consumer"),
        (http_err(400, '{"errors":["Pacticipant openbank-case-coordinator-agent-v2 not found"]}'), None,
         "a name that merely CONTAINS the provider is not this edge"),
        (http_err(400, '{"errors":["Version 1.2.3 not found"]}'), None,
         "a different 'not found' stays an error"),
        # The discriminating case: a DIFFERENT sentence that still ends with an edge side's name
        # right before "not found". Without the "Pacticipant " anchor this would be misread as a
        # never-published provider and silently stop counting a real broker fault.
        (http_err(400, '{"errors":["Branch main for openbank-case-coordinator-agent not found"]}'), None,
         "an edge name in a non-Pacticipant sentence stays an error"),
        (http_err(500, live), None, "the same sentence on a 5xx stays an error — a fault is a fault"),
        (urllib.error.URLError("Connection refused"), None, "a transport failure stays an error"),
    ]
    for err, want, why in classify:
        got = missing_pacticipant(err, "openbank-admin-ui", "openbank-case-coordinator-agent")
        okmark = "ok " if got == want else "BAD"
        print(f"  {okmark} {why:70s} -> {got}")
        if got != want:
            bad.append(why)

    # The floor run-gates holds this gate to: every decision case evaluated above. An emptied
    # table must not pass as a clean one.
    gatelib.subjects(len(cases) + len(checks) + len(dispatch_cases) + 1 + len(classify)
                     + len(admission_cases) + len(fingerprint_checks) + len(history_checks))
    if bad:
        print("\n::error::self-test FAILED: " + "; ".join(bad))
        return 1
    print("\nself-test: every decision branch classified correctly.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
