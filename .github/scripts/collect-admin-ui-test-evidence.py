#!/usr/bin/env python3
"""Build a current Test Intelligence aggregate from trusted main CI artifacts.

This stages per-component runs, PIT and authoritative performance artifacts into a clean
checkout, runs the existing JS collector, then carries only cross-workflow observations
not restaged here from the latest trusted Admin UI snapshot. Missing optional sources are
called out in the report; API failures and malformed present artifacts abort instead
of looking absent.
"""

from __future__ import annotations

import argparse
import importlib.util
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import zipfile
from datetime import datetime
from pathlib import Path, PurePosixPath
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

HERE = Path(__file__).resolve().parent
FINDER_SPEC = importlib.util.spec_from_file_location("latest_main_artifacts", HERE / "find-latest-main-artifacts.py")
if not FINDER_SPEC or not FINDER_SPEC.loader:
    raise RuntimeError("latest-main-artifacts helper is unavailable")
FINDER = importlib.util.module_from_spec(FINDER_SPEC)
FINDER_SPEC.loader.exec_module(FINDER)
ENVELOPE_SPEC = importlib.util.spec_from_file_location("test_intelligence_envelope", HERE / "extract-test-intelligence-envelope.py")
if not ENVELOPE_SPEC or not ENVELOPE_SPEC.loader:
    raise RuntimeError("Test Intelligence envelope validator is unavailable")
ENVELOPES = importlib.util.module_from_spec(ENVELOPE_SPEC)
ENVELOPE_SPEC.loader.exec_module(ENVELOPES)
PERFORMANCE_SPEC = importlib.util.spec_from_file_location("admin_ui_performance_stage", HERE / "stage-admin-ui-performance.py")
if not PERFORMANCE_SPEC or not PERFORMANCE_SPEC.loader:
    raise RuntimeError("performance artifact helper is unavailable")
PERFORMANCE = importlib.util.module_from_spec(PERFORMANCE_SPEC)
PERFORMANCE_SPEC.loader.exec_module(PERFORMANCE)
PITEST_SPEC = importlib.util.spec_from_file_location("stage_pitest_artifacts", HERE / "stage-pitest-artifacts.py")
if not PITEST_SPEC or not PITEST_SPEC.loader:
    raise RuntimeError("PIT artifact helper is unavailable")
PITEST = importlib.util.module_from_spec(PITEST_SPEC)
PITEST_SPEC.loader.exec_module(PITEST)

API_ORIGIN = "https://api.github.com"
PER_PAGE = 100
MAX_ARCHIVE_MEMBERS = 20_000
MAX_ARCHIVE_BYTES = 200 * 1024 * 1024
MAX_MEMBER_BYTES = 64 * 1024 * 1024
SNAPSHOT_PREFIX = "test-intelligence-snapshot-"
SEED_ALIAS = "admin-ui-test-intelligence-seed"
SEEDED_LIST_FIELDS = ("mutations", "performance", "performanceHistory", "history", "runHistory", "testCases")
COMPONENT = re.compile(r"openbank-[a-z0-9]+(?:-[a-z0-9]+)*\Z")
SHA = re.compile(r"[0-9a-f]{7,40}\Z")


class CollectionError(RuntimeError):
    pass


SEED_UNSET = object()


class StripAuthorizationOnCrossHostRedirect(HTTPRedirectHandler):
    """Do not forward the GitHub API token to artifact-storage redirect hosts."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        redirected = super().redirect_request(req, fp, code, msg, headers, newurl)
        if redirected is not None and req.host != redirected.host:
            redirected.remove_header("Authorization")
            redirected.remove_header("authorization")
        return redirected


def require_github_api_url(url: str) -> None:
    parsed = urlsplit(url)
    if (parsed.scheme != "https" or parsed.hostname != "api.github.com" or parsed.port is not None
            or parsed.username is not None or parsed.password is not None):
        raise CollectionError("refusing a GitHub API request outside api.github.com")


RATE_LIMIT_ATTEMPTS = 4
RATE_LIMIT_MAX_WAIT_SECONDS = 300
# Shared across every request: collection runs inside a 30-minute job, so the sum of all
# rate-limit sleeps must leave time to publish. Past it, fail with a diagnostic.
RATE_LIMIT_BUDGET_SECONDS = 900
_RATE_LIMIT_DEADLINE = time.monotonic() + RATE_LIMIT_BUDGET_SECONDS
_GITHUB_API_ATTEMPTS = 0
_CORE_QUOTA_WARNED = False


def rate_limit_wait(exc: HTTPError, attempt: int, now: float | None = None) -> float | None:
    """Seconds to wait before retrying a rate-limited GET, or None when the error is a real answer.

    Only 403/429 that GitHub marks as a limit qualify: Retry-After (secondary limits), or an
    exhausted primary window (x-ratelimit-remaining: 0). A permission 403 carries neither and
    stays final. Admin UI evidence failed 7/7 sampled runs (2026-11-01..08) on a bare HTTP 403
    because this collector had no retry at all.
    """
    if exc.code not in (403, 429):
        return None
    headers = exc.headers or {}
    retry_after = headers.get("Retry-After")
    if retry_after is not None and str(retry_after).strip().isdigit():
        wait = float(retry_after)
    elif headers.get("x-ratelimit-remaining") == "0" and str(headers.get("x-ratelimit-reset", "")).isdigit():
        wait = float(headers["x-ratelimit-reset"]) - (time.time() if now is None else now) + 1
    elif exc.code == 429:
        wait = 60.0 * (2 ** (attempt - 1))
    else:
        return None
    return min(max(wait, 1.0), RATE_LIMIT_MAX_WAIT_SECONDS)


def warn_on_core_quota(headers) -> None:
    global _CORE_QUOTA_WARNED
    if _CORE_QUOTA_WARNED or headers.get("x-ratelimit-resource") != "core":
        return
    used = headers.get("x-ratelimit-used", "")
    limit = headers.get("x-ratelimit-limit", "")
    if used.isdecimal() and limit.isdecimal() and int(limit) > 0 and int(used) * 5 >= int(limit) * 4:
        print(f"::warning title=GitHub REST core quota::Shared installation quota used {used}/{limit} (at least 80%).")
        _CORE_QUOTA_WARNED = True


def open_with_rate_limit_retry(opener, request: Request, timeout: int, sleep=time.sleep,
                               deadline: float | None = None, clock=time.monotonic):
    global _GITHUB_API_ATTEMPTS
    deadline = _RATE_LIMIT_DEADLINE if deadline is None else deadline
    for attempt in range(1, RATE_LIMIT_ATTEMPTS + 1):
        _GITHUB_API_ATTEMPTS += 1
        try:
            response = opener.open(request, timeout=timeout)  # noqa: S310 - origin is fixed by callers
        except HTTPError as exc:
            warn_on_core_quota(exc.headers or {})
            wait = rate_limit_wait(exc, attempt)
            if wait is None or attempt == RATE_LIMIT_ATTEMPTS:
                raise
            if clock() + wait > deadline:
                raise CollectionError(
                    f"GitHub API rate limited (HTTP {exc.code}) and the {RATE_LIMIT_BUDGET_SECONDS}s "
                    "rate-limit budget cannot cover the next wait; failing before the job timeout") from exc
            print(f"::warning::GitHub API rate limited (HTTP {exc.code}); retry {attempt}/"
                  f"{RATE_LIMIT_ATTEMPTS - 1} in {wait:.0f}s", file=sys.stderr)
            sleep(wait)
        else:
            warn_on_core_quota(response.headers)
            return response
    raise AssertionError("unreachable")


def api_json(url: str, token: str) -> dict:
    require_github_api_url(url)
    request = Request(url, headers={
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {token}",
        "X-GitHub-Api-Version": "2022-11-28",
    })
    try:
        opener = build_opener(StripAuthorizationOnCrossHostRedirect)
        with open_with_rate_limit_retry(opener, request, 30) as response:  # noqa: S310 - origin is fixed above
            value = json.load(response)
    except (HTTPError, URLError, TimeoutError, json.JSONDecodeError) as exc:
        status = f"HTTP {exc.code}" if isinstance(exc, HTTPError) else type(exc).__name__
        raise CollectionError(f"GitHub evidence API request failed ({status})") from exc
    if not isinstance(value, dict):
        raise CollectionError("GitHub evidence API returned a non-object response")
    return value


def repo_components(repo: Path) -> list[str]:
    components = sorted(
        path.parent.name for path in repo.glob("openbank-*/version.txt")
        if COMPONENT.fullmatch(path.parent.name)
    )
    if (repo / "openbank-simulation").is_dir():
        components.append("openbank-simulation")
    if not components:
        raise CollectionError("no released service version.txt files were found")
    return sorted(set(components))


def trusted_run(run: dict, repo_slug: str, expected_path: str) -> bool:
    repository = run.get("head_repository")
    repository_name = repository.get("full_name") if isinstance(repository, dict) else repository
    return (
        run.get("event") == "push"
        and run.get("head_branch") == "main"
        and run.get("path") == expected_path
        and repository_name == repo_slug
        and isinstance(run.get("head_sha"), str)
        and re.fullmatch(r"[0-9a-f]{40}", run["head_sha"]) is not None
    )


# Spec conformance (ADR-0273 dimension). Its producer runs on schedule/dispatch, never push,
# so the event set comes from the finder's PRODUCER_EVENTS rather than trusted_run's `push`.
CONFORMANCE_ARTIFACT = "identifier-conformance"
CONFORMANCE_MEMBER = "identifier-conformance.json"
CONFORMANCE_TARGET = "openbank-admin-ui/identifier-conformance/identifier-conformance.json"


def trusted_conformance_run(run: dict, repo_slug: str) -> bool:
    repository = run.get("head_repository")
    repository_name = repository.get("full_name") if isinstance(repository, dict) else repository
    return (
        run.get("event") in FINDER.PRODUCER_EVENTS[CONFORMANCE_ARTIFACT]
        and run.get("head_branch") == "main"
        and run.get("path") == FINDER.producer_of(CONFORMANCE_ARTIFACT)
        and repository_name == repo_slug
        and isinstance(run.get("head_sha"), str)
        and re.fullmatch(r"[0-9a-f]{40}", run["head_sha"]) is not None
    )


def conformance_payload(archive: bytes) -> dict[str, bytes]:
    """Stage only the matrix; its schema is the node collector's to judge (absent != green)."""
    members = safe_archive_members(archive)
    matches = [info for info, path in members if str(path) == CONFORMANCE_MEMBER]
    if len(matches) != 1:
        raise CollectionError(f"{CONFORMANCE_ARTIFACT} artifact has no single {CONFORMANCE_MEMBER}")
    with zipfile.ZipFile(io.BytesIO(archive)) as zipped:
        content = zipped.read(matches[0])
    try:
        json.loads(content.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise CollectionError(f"{CONFORMANCE_ARTIFACT} artifact is not JSON") from exc
    return {CONFORMANCE_TARGET: content}


def trusted_deploy_run(run: dict, repo_slug: str) -> bool:
    repository = run.get("head_repository")
    repository_name = repository.get("full_name") if isinstance(repository, dict) else repository
    return (
        run.get("event") in {"push", "workflow_run", "schedule", "workflow_dispatch"}
        and run.get("head_branch") == "main"
        and run.get("path") == ".github/workflows/admin-ui-deploy.yml"
        and repository_name == repo_slug
        and isinstance(run.get("head_sha"), str)
        and re.fullmatch(r"[0-9a-f]{40}", run["head_sha"]) is not None
    )


# Synthetic journey producers and the envelope prefix each one uploads. Their verdicts are
# runtime observations, not build evidence: the only path that used to stage them was the
# admin-ui BUILD (admin-ui-deploy.yml "Stage immutable per-attempt Test Intelligence
# history"), so whenever no admin-ui build ran the published snapshot re-served the last
# build's verdict. Measured 2026-10-31: a 07:45Z snapshot showed admin-operator-access red
# from 00:40Z although the 05:31Z and 06:22Z runs had passed.
SYNTHETIC_PRODUCERS = (
    (".github/workflows/admin-ui-browser-synthetic.yml", "test-intelligence-run-openbank-admin-ui-"),
    (".github/workflows/synthetic-journeys.yml", "test-intelligence-run-openbank-platform-"),
    (".github/workflows/admin-ui-deployed-auth-gate.yml", "test-intelligence-run-openbank-admin-ui-deployed-session-"),
    # Customer MCP channel (#16617 layer 8): journey + attack-suite verdicts, channel=mcp.
    (".github/workflows/mcp-journeys-nightly.yml", "test-intelligence-run-openbank-platform-mcp-"),
)
# Enough completed runs for collect-test-intelligence.mjs to tell a fresh failure from a
# recovery (retainActionableFailure) without downloading the whole 30-day history.
SYNTHETIC_RUNS = 6
SYNTHETIC_HISTORY_DIR = "openbank-admin-ui/test-run-history"


def trusted_synthetic_run(run: dict, repo_slug: str, expected_path: str) -> bool:
    repository = run.get("head_repository")
    repository_name = repository.get("full_name") if isinstance(repository, dict) else repository
    return (
        run.get("event") in {"push", "schedule", "workflow_dispatch"}
        and run.get("head_branch") == "main"
        and run.get("path") == expected_path
        and run.get("status") == "completed"
        and repository_name == repo_slug
        and isinstance(run.get("head_sha"), str)
        and re.fullmatch(r"[0-9a-f]{40}", run["head_sha"]) is not None
    )


def synthetic_payloads(repo_slug: str, fetch_json, fetch_bytes) -> tuple[dict[str, bytes], list[str]]:
    """Envelopes of the latest trusted main synthetic runs, keyed by staging path.

    A producer that cannot be read is a WARNING, never an empty success: the snapshot then
    falls back to the seed's verdict and says so, instead of silently showing it as fresh."""
    payloads: dict[str, bytes] = {}
    warnings: list[str] = []
    for workflow, prefix in SYNTHETIC_PRODUCERS:
        name = PurePosixPath(workflow).name
        try:
            listing = fetch_json(f"{API_ORIGIN}/repos/{repo_slug}/actions/workflows/{name}/runs"
                                 f"?branch=main&status=completed&per_page={SYNTHETIC_RUNS}")
            runs = listing.get("workflow_runs") if isinstance(listing, dict) else None
            if not isinstance(runs, list):
                raise CollectionError("workflow response has no workflow_runs list")
            staged = 0
            for run in runs[:SYNTHETIC_RUNS]:
                if not isinstance(run, dict) or not trusted_synthetic_run(run, repo_slug, workflow):
                    continue
                inventory = fetch_json(f"{API_ORIGIN}/repos/{repo_slug}/actions/runs/{run['id']}/artifacts?per_page={PER_PAGE}")
                artifacts = inventory.get("artifacts") if isinstance(inventory, dict) else None
                if not isinstance(artifacts, list):
                    raise CollectionError("artifact response has no artifacts list")
                for artifact in artifacts:
                    artifact_name = artifact.get("name") if isinstance(artifact, dict) else None
                    if (not isinstance(artifact_name, str) or not artifact_name.startswith(prefix)
                            or artifact.get("expired") is not False
                            or not re.fullmatch(r"[A-Za-z0-9._-]+", artifact_name)
                            or type(artifact.get("id")) is not int):
                        continue
                    try:
                        envelope = ENVELOPES.extract(fetch_bytes(
                            f"{API_ORIGIN}/repos/{repo_slug}/actions/artifacts/{artifact['id']}/zip"))
                        # Bind the envelope to the run it was downloaded from: an artifact
                        # carrying another run's provenance is not this run's observation.
                        claimed = json.loads(envelope)["run"]
                        commit = claimed.get("commit")
                        if (str(claimed.get("id")) != str(run["id"]) or not isinstance(commit, str)
                                or len(commit) < 7 or not run["head_sha"].startswith(commit)):
                            raise ValueError("envelope provenance differs from its producing run")
                    except (CollectionError, ValueError, KeyError, TypeError, zipfile.BadZipFile) as exc:
                        # One unreadable artifact rejects only itself; the producer's other
                        # runs are still read, so the snapshot keeps every verdict it can prove.
                        warnings.append(f"synthetic envelope {artifact_name} rejected: {exc}")
                        continue
                    payloads[f"{SYNTHETIC_HISTORY_DIR}/{artifact_name}.json"] = envelope
                    staged += 1
            if staged == 0:
                warnings.append(f"No trusted main synthetic envelope was available from {name}; "
                                "its journey verdicts are carried from the last aggregate, not observed now.")
        except CollectionError as exc:
            warnings.append(f"synthetic producer {name} unreadable ({exc}); journey verdicts are carried, not fresh.")
    return payloads, warnings


def trusted_pitest_run(run: dict, repo_slug: str) -> bool:
    repository = run.get("head_repository")
    repository_name = repository.get("full_name") if isinstance(repository, dict) else repository
    return (
        run.get("event") in {"schedule", "workflow_dispatch"}
        and run.get("head_branch") == "main"
        and run.get("path") == ".github/workflows/pitest.yml"
        and run.get("status") == "completed"
        and repository_name == repo_slug
        and isinstance(run.get("head_sha"), str)
        and re.fullmatch(r"[0-9a-f]{40}", run["head_sha"]) is not None
    )


def pitest_payloads(repo_slug: str, fetch_json, fetch_bytes) -> tuple[dict[str, bytes], list[str]]:
    """Stage the newest PIT attempt directly instead of waiting for an Admin UI build."""
    base = f"{API_ORIGIN}/repos/{repo_slug}"
    try:
        completed = fetch_json(f"{base}/actions/workflows/pitest.yml/runs?branch=main&status=completed&per_page={PER_PAGE}")
        every = fetch_json(f"{base}/actions/workflows/pitest.yml/runs?branch=main&per_page={PER_PAGE}")
        run_id = PITEST.select_run(completed, every)
        if run_id is None:
            return {}, ["No completed main PIT run was available; mutation evidence is carried from the last aggregate."]
        selected = next(run for run in every["workflow_runs"] if run.get("id") == run_id)
        if not trusted_pitest_run(selected, repo_slug):
            raise CollectionError("selected PIT run is not trusted main schedule/dispatch evidence")
        inventory = fetch_json(f"{base}/actions/runs/{run_id}/artifacts?per_page={PER_PAGE}")
        planned = PITEST.plan(inventory)
        if not planned:
            return {}, [f"No PIT artifacts were available from run {run_id}; mutation evidence is carried from the last aggregate."]
        payloads: dict[str, bytes] = {}
        with tempfile.TemporaryDirectory(prefix="admin-ui-pitest-payloads-") as directory:
            temporary = Path(directory)
            for artifact_id, _artifact_name, owner in planned:
                archive_path = temporary / f"{artifact_id}.zip"
                archive_path.write_bytes(fetch_bytes(f"{base}/actions/artifacts/{artifact_id}/zip"))
                root = temporary / f"staged-{artifact_id}"
                PITEST.stage(archive_path, owner, root, str(run_id))
                for file in (root / owner / "build" / "reports" / "pitest").rglob("*"):
                    if file.is_file():
                        relative = PurePosixPath(*file.relative_to(root).parts)
                        payloads[str(relative)] = file.read_bytes()
        return payloads, []
    except (ValueError, OSError, StopIteration, zipfile.BadZipFile, json.JSONDecodeError) as exc:
        raise CollectionError(f"PIT artifact collection failed: {exc}") from exc


def safe_archive_members(archive: bytes) -> list[tuple[zipfile.ZipInfo, PurePosixPath]]:
    try:
        zipped = zipfile.ZipFile(io.BytesIO(archive))
    except zipfile.BadZipFile as exc:
        raise CollectionError("artifact archive is corrupt") from exc
    with zipped:
        entries = zipped.infolist()
        if len(entries) > MAX_ARCHIVE_MEMBERS:
            raise CollectionError("artifact archive contains too many members")
        total = 0
        seen: set[str] = set()
        selected: list[tuple[zipfile.ZipInfo, PurePosixPath]] = []
        for info in entries:
            name = info.filename
            path = PurePosixPath(name)
            if (not name or "\\" in name or path.is_absolute() or ".." in path.parts
                    or not path.parts or path.parts[0] in {"", "."}):
                raise CollectionError(f"unsafe artifact archive path: {name!r}")
            if name in seen:
                raise CollectionError(f"duplicate artifact archive member: {name!r}")
            seen.add(name)
            mode = info.external_attr >> 16
            if mode & 0o170000 == 0o120000:
                raise CollectionError(f"artifact archive contains a symlink: {name!r}")
            if info.flag_bits & 0x1:
                raise CollectionError("encrypted artifact archives are not supported")
            if info.file_size > MAX_MEMBER_BYTES:
                raise CollectionError(f"artifact archive member exceeds size limit: {name!r}")
            total += info.file_size
            if total > MAX_ARCHIVE_BYTES:
                raise CollectionError("artifact archive exceeds expanded size limit")
            if not info.is_dir():
                selected.append((info, path))
        return selected


def _timestamp(value: object) -> datetime | None:
    if not isinstance(value, str):
        return None
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    return parsed if parsed.tzinfo is not None else None


def artifact_payload(archive: bytes, component: str, run: dict, *, repo_slug: str,
                     expected_path: str, resolve_attempt=None, artifact_created_at: str | None = None) -> dict[str, bytes]:
    entries = safe_archive_members(archive)
    with zipfile.ZipFile(io.BytesIO(archive)) as zipped:
        envelope_entries = [(info, path) for info, path in entries if path.name == "run.json"]
        if len(envelope_entries) != 1:
            raise CollectionError(f"{component}: expected exactly one run.json, found {len(envelope_entries)}")
        envelope_info, _ = envelope_entries[0]
        raw = zipped.read(envelope_info)
        try:
            envelope = json.loads(raw)
            ENVELOPES.validate(raw)
        except (ValueError, json.JSONDecodeError, TypeError, KeyError) as exc:
            raise CollectionError(f"{component}: run envelope is malformed or incomplete") from exc
        if envelope.get("component") != component:
            raise CollectionError(f"{component}: envelope component identity mismatch")
        evidence_run = envelope["run"]
        claimed_attempt = evidence_run.get("attempt")
        current_attempt = run.get("run_attempt")
        if (evidence_run.get("branch") != "main"
                or evidence_run.get("id") != str(run.get("id"))
                or type(claimed_attempt) is not int or type(current_attempt) is not int
                or not isinstance(run.get("id"), int)):
            raise CollectionError(f"{component}: envelope run identity does not match trusted GitHub run metadata")

        # Artifacts can outlive a later rerun. A lower envelope attempt is accepted
        # only after independently resolving that exact GitHub attempt; current-run
        # metadata alone cannot authenticate bytes emitted by an earlier attempt.
        if claimed_attempt > current_attempt:
            raise CollectionError(f"{component}: envelope claims a future GitHub run attempt")
        if claimed_attempt == current_attempt:
            producer_run = run
        else:
            if resolve_attempt is None:
                raise CollectionError(f"{component}: trusted metadata for the claimed run attempt is unavailable")
            producer_run = resolve_attempt(run["id"], claimed_attempt)
        if (not isinstance(producer_run, dict)
                or not trusted_run(producer_run, repo_slug, expected_path)
                or type(producer_run.get("id")) is not int
                or producer_run.get("id") != run.get("id")
                or type(producer_run.get("run_attempt")) is not int
                or producer_run.get("run_attempt") != claimed_attempt
                or producer_run.get("head_sha") != run.get("head_sha")
                or evidence_run.get("commit") != producer_run.get("head_sha")):
            raise CollectionError(f"{component}: envelope run identity does not match trusted GitHub run metadata")

        observed_at = _timestamp(evidence_run.get("observedAt"))
        created_at = _timestamp(artifact_created_at)
        started_at = _timestamp(producer_run.get("run_started_at"))
        finished_at = _timestamp(producer_run.get("updated_at"))
        if claimed_attempt < current_attempt:
            if not all((started_at, observed_at, created_at, finished_at)):
                raise CollectionError(f"{component}: prior-attempt timestamp provenance is unavailable or invalid")
            if not started_at <= observed_at <= created_at <= finished_at:
                raise CollectionError(f"{component}: prior-attempt timestamp provenance is inconsistent")
        if artifact_created_at is not None and created_at is None:
            raise CollectionError(f"{component}: artifact creation timestamp is invalid")
        if created_at and observed_at and created_at < observed_at:
            raise CollectionError(f"{component}: artifact predates its run envelope")
        if created_at and started_at and created_at < started_at:
            raise CollectionError(f"{component}: artifact predates the claimed producer attempt")
        if created_at and finished_at and created_at > finished_at:
            raise CollectionError(f"{component}: artifact postdates the claimed producer attempt")

        staged = {f"{component}/build/test-intelligence/run.json": raw}
        junit_count = 0
        kover_count = 0
        for info, path in entries:
            parts = path.parts
            if path.name.startswith("TEST-") and path.name.endswith(".xml") and "test-results" in parts:
                index = parts.index("test-results")
                relative = parts[index + 1:]
                if not relative or any(part in {".", ".."} for part in relative):
                    continue
                staged[f"{component}/build/test-results/{'/'.join(relative)}"] = zipped.read(info)
                junit_count += 1
            elif parts[-3:] == ("reports", "kover", "report.xml"):
                staged[f"{component}/build/reports/kover/report.xml"] = zipped.read(info)
                kover_count += 1
        if junit_count > 0 and not any(b"<testsuite" in value or b"<testsuites" in value
                                      for key, value in staged.items() if "/test-results/" in key):
            raise CollectionError(f"{component}: staged JUnit artifacts contain no test suite XML")
        if kover_count > 1:
            raise CollectionError(f"{component}: artifact contains duplicate Kover reports")
        return staged


def _newer(old: dict, current: dict, field: str = "observedAt") -> dict:
    def value(row: dict) -> str:
        result = row
        for part in field.split("."):
            result = result.get(part) if isinstance(result, dict) else None
        return result if isinstance(result, str) else ""
    old_at = value(old)
    current_at = value(current)
    return current if current_at >= old_at else old


def merge_ancillary(core: dict, seed: dict | None, *, authoritative_performance_ids=frozenset()) -> dict:
    if seed is None:
        core.setdefault("warnings", []).append("No retained trusted Admin UI aggregate was available; ancillary sources are unknown.")
        return core
    if seed.get("schemaVersion") != 1 or not isinstance(seed.get("collectedAt"), str):
        raise CollectionError("retained aggregate snapshot has an unsupported schema")
    for field in SEEDED_LIST_FIELDS:
        old_rows = seed.get(field)
        current_rows = core.get(field)
        if field == "performance" and isinstance(old_rows, list):
            current_ids = {row.get("id") for row in current_rows or [] if isinstance(row, dict)}
            old_rows = [row for row in old_rows if not isinstance(row, dict)
                        or row.get("id") not in authoritative_performance_ids or row.get("id") in current_ids]
        if not isinstance(old_rows, list):
            continue
        if not isinstance(current_rows, list) or not current_rows:
            core[field] = old_rows
            continue
        if field == "history":
            keyed = {row.get("collectedAt"): row for row in old_rows if isinstance(row, dict) and row.get("collectedAt")}
            keyed.update({row.get("collectedAt"): row for row in current_rows if isinstance(row, dict) and row.get("collectedAt")})
            core[field] = sorted(keyed.values(), key=lambda row: row["collectedAt"])[-30:]
        elif field == "runHistory":
            keyed = {}
            for row in [*old_rows, *current_rows]:
                run = row.get("run") if isinstance(row, dict) else None
                if not isinstance(run, dict):
                    continue
                key = (row.get("component"), str(run.get("id")), str(run.get("attempt")))
                keyed[key] = _newer(keyed[key], row, "run.observedAt") if key in keyed else row
            core[field] = sorted(keyed.values(), key=lambda row: row.get("run", {}).get("observedAt", ""), reverse=True)[:500]
        elif field == "testCases":
            keyed = {row["fingerprint"]: row for row in old_rows if isinstance(row, dict) and row.get("fingerprint")}
            for row in current_rows:
                if not isinstance(row, dict) or not row.get("fingerprint"):
                    continue
                old = keyed.get(row["fingerprint"])
                keyed[row["fingerprint"]] = _newer(old, row, "lastObservedAt") if old else row
            core[field] = sorted(keyed.values(), key=lambda row: row.get("lastObservedAt", ""), reverse=True)
        elif field == "performanceHistory":
            keyed = {f"{row.get('id')}:{row.get('collectedAt')}": row for row in old_rows if isinstance(row, dict)}
            keyed.update({f"{row.get('id')}:{row.get('collectedAt')}": row for row in current_rows if isinstance(row, dict)})
            core[field] = sorted(keyed.values(), key=lambda row: (row.get("id", ""), row.get("collectedAt", "")))
        else:
            # Performance is per scenario: multiple scenarios can share a component (or None).
            key_field = "id" if field == "performance" else "component"
            keyed = {row.get(key_field, row.get("id")): row for row in old_rows if isinstance(row, dict)}
            for row in current_rows:
                if not isinstance(row, dict):
                    continue
                key = row.get(key_field, row.get("id"))
                old = keyed.get(key)
                keyed[key] = (row if field == "performance" and key in authoritative_performance_ids
                              else _newer(old, row) if old else row)
            core[field] = list(keyed.values())

    # The current checkout supplies the authoritative catalogue and controls. Carry only
    # a newer immutable CI verdict for the same declared journey; never copy old definitions.
    old_journeys = {row.get("id"): row for row in seed.get("syntheticJourneys", []) if isinstance(row, dict)}
    for journey in core.get("syntheticJourneys", []):
        old = old_journeys.get(journey.get("id")) if isinstance(journey, dict) else None
        old_ci, current_ci = old.get("ci") if old else None, journey.get("ci") if isinstance(journey, dict) else None
        if isinstance(old_ci, dict) and (not isinstance(current_ci, dict)
                or (old_ci.get("observedAt") or "") > (current_ci.get("observedAt") or "")):
            journey["ci"] = old_ci

    # Retain prior client evidence only for surfaces where this collection has no new run.
    old_clients = {row.get("id"): row for row in seed.get("clientExperiences", []) if isinstance(row, dict)}
    for client in core.get("clientExperiences", []):
        old = old_clients.get(client.get("id")) if isinstance(client, dict) else None
        if old and not client.get("evidence") and old.get("evidence"):
            client["evidence"] = old["evidence"]
        if old and isinstance(old.get("rum"), dict) and isinstance(client.get("rum"), dict):
            for key in ("observedAt", "source", "sampledSpansLast7d", "errorSpansLast7d"):
                if client["rum"].get(key) is None and old["rum"].get(key) is not None:
                    client["rum"][key] = old["rum"][key]

    # Preserve broker verdicts only for the same committed Pact version. New or changed
    # Pacts keep the fresh collector's pending state rather than inheriting another version's pass.
    old_contracts = {(row.get("pactFile"), row.get("consumer"), row.get("provider"), row.get("consumerVersion")): row
                     for row in seed.get("contracts", []) if isinstance(row, dict)}
    for contract in core.get("contracts", []):
        key = (contract.get("pactFile"), contract.get("consumer"), contract.get("provider"), contract.get("consumerVersion"))
        old = old_contracts.get(key)
        if old and contract.get("state") in {"pending", "unknown", "not-run"}:
            for field in ("state", "providerVersion", "observedAt", "interactions", "verificationDetail", "unavailableReason"):
                if field in old:
                    contract[field] = old[field]
    core.setdefault("warnings", []).append(
        f"Cross-workflow history and observations were reused from trusted aggregate collected at {seed['collectedAt']}; current repository catalogues and service component posture were recollected."
    )
    # Keep the JS collector's existing detail window after merging historical
    # rows: otherwise every publication can grow beyond that bounded window.
    # Aggregate execution totals remain complete and independent of these rows.
    cases = core.get("testCases")
    if isinstance(cases, list) and len(cases) > 2000:
        priority = {"flaky": 0, "failing": 1, "skipped": 2, "stable": 3}
        core["testCases"] = sorted(cases, key=lambda row: (
            priority.get(row.get("state"), 4), -row.get("wastedDurationMs", 0), row.get("name", ""),
        ))[:2000]
        core["warnings"].append(
            f"Test-case detail is limited to 2000 prioritized rows; {len(cases) - 2000} historical detail rows omitted. Component execution totals are unchanged."
        )
    return core


def aggregate_report(archive: bytes, *, named_seed: bool = False) -> tuple[dict, dict | None]:
    """Read the original report unchanged; the alias adds a producer-only sidecar."""
    try:
        entries = safe_archive_members(archive)
        with zipfile.ZipFile(io.BytesIO(archive)) as zipped:
            reports = [(info, path) for info, path in entries if path.name == "test-intelligence.json"]
            if len(reports) != 1:
                raise CollectionError("aggregate snapshot artifact must contain exactly one test-intelligence.json")
            report = json.loads(zipped.read(reports[0][0]))
            provenance = None
            if named_seed:
                files = {str(path): info for info, path in entries if not info.is_dir()}
                if set(files) != {"test-intelligence.json", "seed-provenance.json"}:
                    raise CollectionError("named aggregate must contain report and provenance only")
                provenance = json.loads(zipped.read(files["seed-provenance.json"]))
    except (zipfile.BadZipFile, json.JSONDecodeError, ValueError) as exc:
        if isinstance(exc, CollectionError):
            raise
        raise CollectionError("aggregate snapshot archive is corrupt") from exc
    if (not isinstance(report, dict) or report.get("schemaVersion") != 1
            or not isinstance(report.get("components"), list) or not isinstance(report.get("totals"), dict)):
        raise CollectionError("aggregate snapshot schema is incomplete")
    return report, provenance


# build-push-admin-ui.sh bakes this exact unavailable marker when collection fails.
# It contains no observations. Never import its totals or timestamp as evidence.
UNAVAILABLE_REPORT = {
    "schemaVersion": 1, "collectedAt": "1970-01-01T00:00:00.000Z", "warnings": ["collector failed"],
    "components": [], "contracts": [], "mutations": [], "performance": [], "syntheticJourneys": [],
    "clientExperiences": [], "history": [], "runHistory": [], "testCases": [],
    "totals": {"components": 0, "componentsWithExecutionEvidence": 0, "moneyPathComponents": 0,
               "failingEvidence": 0, "missingEvidence": 0, "staleEvidence": 0},
}


def named_aggregate(repo_slug: str, token: str) -> tuple[bool, dict | None]:
    """One complete exact-name inventory; absent or expired aliases permit legacy lookup."""
    artifacts = []
    total = None
    page = 1
    while total is None or len(artifacts) < total:
        query = urlencode({"name": SEED_ALIAS, "per_page": PER_PAGE, "page": page})
        listing = api_json(f"{API_ORIGIN}/repos/{repo_slug}/actions/artifacts?{query}", token)
        page_artifacts, page_total = listing.get("artifacts"), listing.get("total_count")
        if not isinstance(page_artifacts, list) or type(page_total) is not int or page_total < 0:
            raise CollectionError("named aggregate inventory is incomplete or invalid")
        if total is None:
            total = page_total
        expected = min(PER_PAGE, total - (page - 1) * PER_PAGE)
        if page_total != total or len(page_artifacts) != expected:
            raise CollectionError("named aggregate inventory is incomplete or invalid")
        artifacts.extend(page_artifacts)
        page += 1
    if not artifacts:
        return False, None
    identities = set()
    for artifact in artifacts:
        if (not isinstance(artifact, dict) or artifact.get("name") != SEED_ALIAS
                or type(artifact.get("id")) is not int or artifact["id"] <= 0
                or artifact["id"] in identities or _timestamp(artifact.get("created_at")) is None
                or type(artifact.get("expired")) is not bool):
            raise CollectionError("named aggregate artifact identity is invalid or ambiguous")
        identities.add(artifact["id"])
    ordered = sorted(artifacts, key=lambda item: (_timestamp(item["created_at"]), item["id"]), reverse=True)
    seen_runs = set()
    for artifact in ordered:
        producer = artifact.get("workflow_run")
        run_id = producer.get("id") if isinstance(producer, dict) else None
        if (type(run_id) is not int or run_id <= 0 or run_id in seen_runs
                or producer.get("head_branch") != "main"
                or not isinstance(producer.get("head_sha"), str)
                or re.fullmatch(r"[0-9a-f]{40}", producer["head_sha"]) is None):
            raise CollectionError("named aggregate producer is invalid or ambiguous")
        seen_runs.add(run_id)
    # The short-lived alias can remain listed after expiry. Its immutable snapshot
    # has longer retention; only a complete, structurally valid all-expired
    # inventory authorizes that legacy lookup. Unknown expiration is never absence.
    if all(artifact["expired"] for artifact in ordered):
        return False, None
    unavailable = False
    for artifact in ordered:
        if artifact["expired"]:
            continue
        producer = artifact["workflow_run"]
        run_id = producer["id"]
        run = api_json(f"{API_ORIGIN}/repos/{repo_slug}/actions/runs/{run_id}", token)
        if (not trusted_deploy_run(run, repo_slug) or run.get("status") != "completed"
                or run.get("conclusion") != "success"):
            continue
        if (type(run.get("id")) is not int or run["id"] != run_id
                or type(run.get("run_attempt")) is not int or run["run_attempt"] <= 0
                or producer.get("head_sha") != run["head_sha"] or producer.get("head_branch") != "main"):
            raise CollectionError("named aggregate producer identity mismatch")
        raw = api_bytes(f"{API_ORIGIN}/repos/{repo_slug}/actions/artifacts/{artifact['id']}/zip", token)
        report, provenance = aggregate_report(raw, named_seed=True)
        if (not isinstance(provenance, dict) or set(provenance) != {"schemaVersion", "runId", "attempt", "sourceSha", "workflowSha"}
                or type(provenance.get("schemaVersion")) is not int or provenance["schemaVersion"] != 1
                or type(provenance.get("runId")) is not int or provenance["runId"] != run_id
                or type(provenance.get("attempt")) is not int or provenance["attempt"] != run["run_attempt"]
                or provenance.get("workflowSha") != run["head_sha"]
                or not isinstance(provenance.get("sourceSha"), str)
                or re.fullmatch(r"[0-9a-f]{40}", provenance["sourceSha"]) is None):
            raise CollectionError("named aggregate attempt/source provenance mismatch")
        started, collected, created, updated = (_timestamp(run.get("run_started_at")),
            _timestamp(report.get("collectedAt")), _timestamp(artifact.get("created_at")), _timestamp(run.get("updated_at")))
        if started and created and updated and started <= created <= updated and report == UNAVAILABLE_REPORT:
            unavailable = True
            continue
        if not all((started, collected, created, updated)) or not started <= collected <= created <= updated:
            raise CollectionError("named aggregate attempt timestamps are invalid or inconsistent")
        return True, report
    if unavailable:
        # Keep legacy discovery disabled. The caller recollects core evidence and
        # explicitly warns that ancillary results are unknown.
        return True, None
    raise CollectionError("named aggregate exists but no successful trusted unexpired producer is available")


def latest_aggregate(repo_slug: str, token: str) -> dict | None:
    """Prefer the bounded alias; retain legacy discovery only during migration."""
    present, report = named_aggregate(repo_slug, token)
    if present:
        return report
    workflow_url = f"{API_ORIGIN}/repos/{repo_slug}/actions/workflows/admin-ui-deploy.yml/runs?branch=main&status=success&per_page={PER_PAGE}"
    runs = api_json(workflow_url, token).get("workflow_runs")
    if not isinstance(runs, list):
        raise CollectionError("Admin UI deploy workflow response has no workflow_runs list")
    ordered = sorted((run for run in runs if isinstance(run, dict)),
                     key=lambda run: (run.get("run_started_at") or run.get("created_at") or "", run.get("id", 0)), reverse=True)
    for run in ordered[:PER_PAGE]:
        run_id = run.get("id")
        if not isinstance(run_id, int) or run_id <= 0:
            continue
        run_details = api_json(f"{API_ORIGIN}/repos/{repo_slug}/actions/runs/{run_id}", token)
        if not trusted_deploy_run(run_details, repo_slug) or run_details.get("conclusion") != "success":
            continue
        inventory_url = f"{API_ORIGIN}/repos/{repo_slug}/actions/runs/{run_id}/artifacts?per_page={PER_PAGE}"
        artifacts = api_json(inventory_url, token).get("artifacts")
        if not isinstance(artifacts, list):
            raise CollectionError("Admin UI deploy artifact response has no artifacts list")
        expected_name = f"{SNAPSHOT_PREFIX}{run_id}-{run.get('run_attempt')}"
        matching = [artifact for artifact in artifacts if isinstance(artifact, dict)
                    and artifact.get("name") == expected_name and not artifact.get("expired")]
        if not matching:
            continue
        matching.sort(key=lambda artifact: (artifact.get("created_at", ""), artifact.get("id", 0)), reverse=True)
        artifact = matching[0]
        artifact_id = artifact.get("id")
        if not isinstance(artifact_id, int) or artifact_id <= 0:
            raise CollectionError("aggregate snapshot artifact has no valid id")
        archive_url = f"{API_ORIGIN}/repos/{repo_slug}/actions/artifacts/{artifact_id}/zip"
        archive = api_bytes(archive_url, token)
        report, _ = aggregate_report(archive)
        return report
    return None


def api_bytes(url: str, token: str) -> bytes:
    require_github_api_url(url)
    request = Request(url, headers={
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {token}",
        "X-GitHub-Api-Version": "2022-11-28",
    })
    try:
        opener = build_opener(StripAuthorizationOnCrossHostRedirect)
        with open_with_rate_limit_retry(opener, request, 60) as response:  # noqa: S310 - origin is fixed above
            value = response.read(MAX_ARCHIVE_BYTES + 1)
            if len(value) > MAX_ARCHIVE_BYTES:
                raise CollectionError("compressed artifact archive exceeds size limit")
            return value
    except (HTTPError, URLError, TimeoutError) as exc:
        status = f"HTTP {exc.code}" if isinstance(exc, HTTPError) else type(exc).__name__
        raise CollectionError(f"GitHub artifact download failed ({status})") from exc


def performance_authority(core: dict, staging: dict, repo_slug: str) -> set[str]:
    """Latest trusted workflow selection overrides retained passes, including absence.

    Missing rows describe collection status from workflow metadata; they are not
    producer envelopes or measurements and carry no inherited metrics/run verdict.
    """
    rows = core.setdefault("performance", [])
    keyed = {row.get("id"): row for row in rows if isinstance(row, dict)}
    if len(keyed) != len(rows):
        raise CollectionError("performance collector returned ambiguous scenario identities")
    authoritative = set()
    for source in staging["sources"]:
        selected = {entry["scenario_id"]: entry for entry in source["selected"]}
        missing = {entry["scenario_id"]: entry for entry in source["missing"]}
        for entry in source["expected"]:
            identifier = entry["scenario_id"]
            authoritative.add(identifier)
            row = keyed.get(identifier)
            if row is None:
                if identifier in selected:
                    raise CollectionError(f"selected performance scenario is not declared: {identifier}")
                continue  # A removed declaration must not be resurrected from a producer.
            path = PurePosixPath(row.get("source", ""))
            component = path.parts[0] if path.parts and path.parts[0].startswith("openbank-") else None
            calculated = component + "-" + path.stem.removeprefix("openbank-") if component else path.stem
            expected_component = None if (identifier, entry["component"]) in {
                ("money-path-smoke", "openbank-money-path"), ("security-abuse-smoke", "openbank-security-abuse")
            } else entry["component"]
            definition_path = ((len(path.parts) == 5 and path.parts[:4] == (component, "src", "test", "k6"))
                               if component else len(path.parts) == 3 and path.parts[:2] == ("perf", "k6"))
            if (calculated != identifier or component != expected_component
                    or row.get("component") != expected_component or path.suffix != ".js" or not definition_path):
                raise CollectionError(f"performance collector scenario identity mismatch: {identifier}")
            if identifier in selected:
                run = row.get("run")
                if (not isinstance(run, dict) or str(run.get("id")) != str(source["run_id"])
                        or run.get("commit") != source["commit"] or run.get("branch") != "main"
                        or type(run.get("attempt")) is not int or not 1 <= run["attempt"] <= source["attempt"]
                        or run.get("url") != f"https://github.com/{repo_slug}/actions/runs/{source['run_id']}"):
                    raise CollectionError(f"selected performance row lost verified provenance: {identifier}")
                producer_state = selected[identifier].get("state")
                if producer_state and row.get("state") not in ({"passed", "stale", "unknown"} if producer_state == "passed" else {producer_state}):
                    raise CollectionError(f"selected performance row changed producer verdict: {identifier}")
                continue
            reason = missing.get(identifier, {}).get("reason", "latest selection has no attributable evidence")
            for field in ("metrics", "run", "thresholdResults"):
                row.pop(field, None)
            row.update({"state": "unknown", "observedAt": source.get("observed_at"),
                        "detail": f"{source['workflow']} ({source['scope']}): {reason}.",
                        "collectionStatus": {"scope": source["scope"], "reason": reason,
                            "workflow": source["workflow"], "runId": source["run_id"],
                            "attempt": source["attempt"], "commit": source.get("commit")}})
    return authoritative


def collect(repo: Path, output: Path, repo_slug: str, token: str, *,
            fetch_page=None, fetch_run=None, fetch_attempt=None, fetch_archive=None,
            seed=SEED_UNSET, run_collector=None, performance_stage=None, synthetic_stage=None,
            pitest_stage=None) -> dict:
    components = repo_components(repo)
    if not token:
        raise CollectionError("GITHUB_TOKEN is required to read trusted CI artifacts")
    artifact_cache: dict[str, dict] = {}
    run_cache: dict[int, dict] = {}
    attempt_cache: dict[tuple[int, int], dict] = {}

    def page(name: str, page_number: int) -> list[dict]:
        if fetch_page:
            artifacts = fetch_page(name, page_number)
        else:
            query = urlencode({"name": name, "per_page": PER_PAGE, "page": page_number})
            result = api_json(f"{API_ORIGIN}/repos/{repo_slug}/actions/artifacts?{query}", token)
            artifacts = result.get("artifacts")
            if not isinstance(artifacts, list):
                raise CollectionError(f"artifact inventory for {name} has no artifacts list")
        for artifact in artifacts:
            if isinstance(artifact, dict) and isinstance(artifact.get("id"), int):
                artifact_cache[str(artifact["id"])] = artifact
        return artifacts

    def workflow_run(run_id: int) -> dict:
        if fetch_run:
            if run_id not in run_cache:
                run_cache[run_id] = fetch_run(run_id)
        elif run_id not in run_cache:
            run_cache[run_id] = api_json(f"{API_ORIGIN}/repos/{repo_slug}/actions/runs/{run_id}", token)
        value = run_cache[run_id]
        head_repo = value.get("head_repository")
        return {
            "path": value.get("path"), "event": value.get("event"),
            "head_repository": head_repo.get("full_name") if isinstance(head_repo, dict) else None,
            "head_sha": value.get("head_sha"), "head_branch": value.get("head_branch"),
            "run_attempt": value.get("run_attempt"), "id": value.get("id"), "status": value.get("status"),
            "run_started_at": value.get("run_started_at"), "updated_at": value.get("updated_at"),
        }

    def workflow_attempt(run_id: int, attempt: int) -> dict:
        key = (run_id, attempt)
        if key not in attempt_cache:
            if fetch_attempt:
                attempt_cache[key] = fetch_attempt(run_id, attempt)
            else:
                attempt_cache[key] = api_json(
                    f"{API_ORIGIN}/repos/{repo_slug}/actions/runs/{run_id}/attempts/{attempt}", token)
        value = attempt_cache[key]
        head_repo = value.get("head_repository")
        return {
            "path": value.get("path"), "event": value.get("event"),
            "head_repository": head_repo.get("full_name") if isinstance(head_repo, dict) else None,
            "head_sha": value.get("head_sha"), "head_branch": value.get("head_branch"),
            "run_attempt": value.get("run_attempt"), "id": value.get("id"),
            "run_started_at": value.get("run_started_at"), "updated_at": value.get("updated_at"),
        }

    planned: list[tuple[str, int | None]] = []
    for component in components:
        name = f"test-intelligence-{component}"
        try:
            artifact_id = FINDER.latest_main_artifact(name, page, workflow_run, repo_slug)
        except (FINDER.ArtifactApiError, ValueError, OSError) as exc:
            raise CollectionError(f"artifact lookup failed for {component}: {exc}") from exc
        planned.append((component, int(artifact_id) if artifact_id is not None else None))

    try:
        conformance_id = FINDER.latest_main_artifact(CONFORMANCE_ARTIFACT, page, workflow_run, repo_slug)
    except (FINDER.ArtifactApiError, ValueError, OSError) as exc:
        raise CollectionError(f"artifact lookup failed for {CONFORMANCE_ARTIFACT}: {exc}") from exc

    seed_report = latest_aggregate(repo_slug, token) if seed is SEED_UNSET else seed
    if fetch_archive:
        get_archive = fetch_archive
    else:
        get_archive = lambda artifact_id: api_bytes(
            f"{API_ORIGIN}/repos/{repo_slug}/actions/artifacts/{artifact_id}/zip", token)

    created_files: list[Path] = []
    created_dirs: list[Path] = []
    absent = []

    def stage_payloads(payloads):
        targets = []
        for relative, content in payloads.items():
            if not isinstance(relative, str):
                raise CollectionError("invalid evidence staging path or payload")
            path = PurePosixPath(relative)
            if ("\\" in relative or path.is_absolute()
                    or not path.parts or any(part in {".", ".."} for part in relative.split("/"))
                    or not isinstance(content, bytes)):
                raise CollectionError("invalid evidence staging path or payload")
            target = repo / relative
            parent = target
            while parent != repo:
                if parent.is_symlink():
                    raise CollectionError(f"refusing symlink evidence staging path: {relative}")
                parent = parent.parent
            if target.exists():
                raise CollectionError(f"refusing to mix downloaded evidence with pre-existing path: {relative}")
            targets.append((target, content))
        for target, content in targets:
            missing_dirs = []
            parent = target.parent
            while parent != repo and not parent.exists():
                missing_dirs.append(parent)
                parent = parent.parent
            target.parent.mkdir(parents=True, exist_ok=True)
            created_dirs.extend(reversed(missing_dirs))
            with target.open("xb") as stream:
                created_files.append(target)
                stream.write(content)

    performance_json_cache = {}
    performance_bytes_cache = {}

    def performance_json(url):
        if url not in performance_json_cache:
            performance_json_cache[url] = api_json(url, token)
        return performance_json_cache[url]

    def performance_bytes(url):
        if url not in performance_bytes_cache:
            performance_bytes_cache[url] = api_bytes(url, token)
        return performance_bytes_cache[url]

    def performance_log(job_id):
        if type(job_id) is not int or job_id <= 0:
            raise CollectionError("invalid performance scope job identity")
        payload = performance_bytes(f"{API_ORIGIN}/repos/{repo_slug}/actions/jobs/{job_id}/logs")
        if len(payload) > PERFORMANCE.MAX_JSON_BYTES:
            raise CollectionError("performance scope log exceeds size limit")
        return payload.decode("utf-8", errors="strict")

    try:
        for component, artifact_id in planned:
            if artifact_id is None:
                absent.append(component)
                continue
            metadata = artifact_cache.get(str(artifact_id))
            if not isinstance(metadata, dict):
                raise CollectionError(f"selected artifact metadata for {component} is missing")
            workflow_metadata = metadata.get("workflow_run")
            run_id = workflow_metadata.get("id") if isinstance(workflow_metadata, dict) else None
            if not isinstance(run_id, int):
                raise CollectionError(f"selected artifact for {component} has no workflow run provenance")
            trusted = workflow_run(run_id)
            producer = FINDER.producer_of(f"test-intelligence-{component}")
            if not trusted_run(trusted, repo_slug, producer) or metadata.get("expired"):
                raise CollectionError(f"selected artifact for {component} is not from trusted main")
            archive = get_archive(artifact_id)
            payloads = artifact_payload(
                archive, component, trusted, repo_slug=repo_slug,
                expected_path=producer,
                resolve_attempt=workflow_attempt,
                artifact_created_at=metadata.get("created_at"),
            )
            stage_payloads(payloads)

        if pitest_stage:
            pitest, pitest_warnings = pitest_stage()
        else:
            pitest, pitest_warnings = pitest_payloads(
                repo_slug, lambda url: api_json(url, token), lambda url: api_bytes(url, token))
        stage_payloads(pitest)

        try:
            performance = (performance_stage or PERFORMANCE.stage_performance)(
                repo, repo_slug, performance_json, performance_bytes,
                safe_archive_members=safe_archive_members, validate_envelope=ENVELOPES.validate,
                fetch_log=performance_log)
        except PERFORMANCE.StageError as exc:
            raise CollectionError(f"performance artifact collection failed: {exc}") from exc
        stage_payloads(performance["payloads"])

        if synthetic_stage:
            synthetic, synthetic_warnings = synthetic_stage()
        else:
            synthetic, synthetic_warnings = synthetic_payloads(
                repo_slug, lambda url: api_json(url, token), lambda url: api_bytes(url, token))
        stage_payloads(synthetic)

        warnings = list(performance["warnings"]) + pitest_warnings + synthetic_warnings
        if conformance_id is None:
            warnings.append(f"No trusted main {CONFORMANCE_ARTIFACT} artifact was available; spec conformance is no evidence, not passed.")
        else:
            metadata = artifact_cache.get(str(conformance_id))
            workflow_metadata = metadata.get("workflow_run") if isinstance(metadata, dict) else None
            run_id = workflow_metadata.get("id") if isinstance(workflow_metadata, dict) else None
            if (not isinstance(run_id, int) or metadata.get("expired")
                    or not trusted_conformance_run(workflow_run(run_id), repo_slug)):
                raise CollectionError(f"selected {CONFORMANCE_ARTIFACT} artifact is not from trusted main")
            stage_payloads(conformance_payload(get_archive(int(conformance_id))))
        if absent:
            warnings.append("No retained trusted main run envelope was available for: " + ", ".join(absent) + ". Their execution evidence is unknown, not passed.")
        if seed_report is None:
            warnings.append("No retained trusted aggregate snapshot was available; ancillary evidence is unknown.")
        with tempfile.TemporaryDirectory(prefix="admin-ui-test-intelligence-") as directory:
            generated = Path(directory) / "test-intelligence.json"
            collector = repo / "openbank-admin-ui/scripts/collect-test-intelligence.mjs"
            command = ["node", str(collector), "--repo", str(repo), "--out", str(generated)]
            (run_collector or subprocess.run)(command, cwd=repo, check=True)
            core = json.loads(generated.read_text(encoding="utf-8"))
        authoritative_ids = performance_authority(core, performance, repo_slug)
        report = merge_ancillary(core, seed_report, authoritative_performance_ids=authoritative_ids)
        report.setdefault("warnings", []).extend(warnings)
        output.parent.mkdir(parents=True, exist_ok=True)
        # This is a transport snapshot, not a reviewed source document. Preserve
        # every observation while avoiding whitespace consuming the shared 2 MiB
        # publisher/reader budget. Both boundaries still reject oversized data.
        output.write_text(json.dumps(report, separators=(",", ":"), ensure_ascii=False) + "\n", encoding="utf-8")
        return {"components": components, "staged": [component for component, aid in planned if aid is not None],
                "missing": absent, "seededAncillary": seed_report is not None, "output": str(output)}
    finally:
        for file in reversed(created_files):
            file.unlink(missing_ok=True)
        for parent in reversed(created_dirs):
            if parent.is_dir():
                try:
                    parent.rmdir()
                except OSError:
                    pass


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=Path.cwd())
    parser.add_argument("--out", type=Path, default=None)
    parser.add_argument("--repo-slug", default=os.environ.get("GITHUB_REPOSITORY"))
    args = parser.parse_args()
    token = os.environ.get("GITHUB_TOKEN", "")
    try:
        if not args.repo_slug:
            raise CollectionError("--repo-slug or GITHUB_REPOSITORY is required")
        output = args.out or args.repo_root / "openbank-admin-ui/test-intelligence.json"
        result = collect(args.repo_root.resolve(), output.resolve(), args.repo_slug, token)
        print(json.dumps(result, sort_keys=True))
    except (CollectionError, OSError, ValueError, subprocess.CalledProcessError, json.JSONDecodeError) as exc:
        print(f"Test Intelligence collection failed: {exc}", file=sys.stderr)
        return 1
    finally:
        print(f"::notice title=github-rest-attempts::Test Intelligence REST attempts={_GITHUB_API_ATTEMPTS}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
