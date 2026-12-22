# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""Verify that an exact main Services CI run built and contracted one service.

Used by auto-deploy reconcile before it borrows a Pact verdict for an equivalent
tree. A broker tag is not provenance: this checks a completed successful run of
the Services CI workflow, its exact SHA/attempt, all-green, and the service's own
build and contract child jobs. Every API or schema failure is a refusal.
"""

from __future__ import annotations

import functools
import hashlib
from http.client import IncompleteRead
import json
import os
import re
import runpy
import subprocess
import sys
import tempfile
import time
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urljoin, urlsplit
from urllib.request import Request, urlopen

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
MAX_API_PAGES = 20
JOBS_PER_PAGE = 20
API_READ_ATTEMPTS = 3
RECONCILE_RESOLUTION_SECONDS = 420
CANDIDATE_WORKERS = 8
# A matrix job whose job-level `if:` is false is never expanded: the attempt lists ONE
# skipped job named with the literal, unexpanded template. Both recognized metadata
# contracts (sharded and per-module) are spelled out; nothing else is a placeholder.
UNEXPANDED_METADATA_JOB = re.compile(
    r"verification-metadata \(\$\{\{ matrix\.(?:shard\.label|module) \}\}\)"
)


def _require_time_remaining(deadline: float | None) -> None:
    if deadline is not None and time.monotonic() >= deadline:
        raise ResolutionBudgetExceeded()


def _bounded_timeout(deadline: float | None, maximum: float) -> float:
    _require_time_remaining(deadline)
    if deadline is None:
        return maximum
    return min(maximum, deadline - time.monotonic())


class VerificationError(Exception):
    pass


class ResolutionBudgetExceeded(VerificationError):
    """RECONCILE_RESOLUTION_SECONDS ran out. The evidence read so far is still valid.

    The batch resolver converts this into an UnresolvedServicesError carrying what it had
    already proven, so a long older-source search refuses only the services it had not reached
    (2026-11-14: every scheduled reconcile tick refused all 12 services this way).
    """

    def __init__(self) -> None:
        super().__init__("reconcile source resolution exceeded its time budget")


class TransientApiError(VerificationError):
    """GitHub refused the read for quota, not for content: retry later, never "no source".

    A 403/429 carrying `X-RateLimit-Remaining: 0` or a `Retry-After` hint is the installation
    (or secondary) rate limit. The evidence was not read, so it still refuses everything, but
    it must not be reported as "no verified source": run 43687091057 (2026-11-15) said exactly
    that about 18 services whose sources it never got to look at, and the next tick, with
    quota restored, is the remedy. A permission denial is also HTTP 403; it carries neither
    hint and stays an ordinary refusal.
    """


class UnresolvedServicesError(VerificationError):
    """The run listing was read in full and some services have no proven source in it.

    Unlike every other VerificationError this is a fact about SPECIFIC services, not about the
    evidence pipeline: the API answered, pagination was consistent, the deadline held, and the
    named services simply have no green build+contract with an exact Pact version at a
    tree-equivalent ancestor. It carries what WAS proven so the caller can refuse only the
    missing members. Before this, one unbuilt service refused the whole reconcile batch and
    stranded every proven peer with it (2026-11-11..13: a sanctions-service fix on main never
    deployed because anacredit and card-issuance had no source).
    """

    def __init__(
        self,
        message: str,
        resolved: dict,
        missing: list[str],
        budget_exhausted: bool = False,
    ):
        super().__init__(message)
        self.resolved = resolved
        self.missing = missing
        # True when `missing` were not REACHED (time ran out), not searched and found absent.
        self.budget_exhausted = budget_exhausted


def _read_backoff(attempt: int, deadline: float | None) -> None:
    delay = 2 ** attempt
    if deadline is not None and time.monotonic() + delay >= deadline:
        raise ResolutionBudgetExceeded()
    time.sleep(delay)


def _read_json_page(request: Request, deadline: float | None) -> tuple[dict, str]:
    """Retry only transient GET failures; never consume a partial response as evidence."""
    for attempt in range(API_READ_ATTEMPTS):
        try:
            timeout = 20 if deadline is None else min(20, deadline - time.monotonic())
            if timeout <= 0:
                raise ResolutionBudgetExceeded()
            with urlopen(request, timeout=timeout) as response:
                body = json.loads(response.read())
                link_header = response.headers.get("Link", "")
            return body, link_header
        except HTTPError as exc:
            if (
                request.get_method() == "GET"
                and exc.code in {500, 502, 503, 504}
                and (not exc.headers or exc.headers.get("X-RateLimit-Remaining") != "0")
                and attempt + 1 < API_READ_ATTEMPTS
            ):
                exc.close()
                _read_backoff(attempt, deadline)
                continue
            # Request headers and response bodies may contain credentials or untrusted
            # text. Report only the endpoint path, status and numeric quota hints.
            endpoint = urlsplit(request.full_url).path
            details = [f"HTTP {exc.code}"]
            hints: dict[str, str] = {}
            for header, label in (
                ("X-RateLimit-Remaining", "rate-limit-remaining"),
                ("X-RateLimit-Reset", "rate-limit-reset"),
                ("Retry-After", "retry-after"),
            ):
                value = exc.headers.get(header) if exc.headers else None
                if value is not None and re.fullmatch(r"[0-9]{1,12}", str(value)):
                    details.append(f"{label}={value}")
                    hints[label] = str(value)
            message = f"GitHub Actions API {endpoint} failed ({'; '.join(details)})"
            if exc.code in {403, 429} and (
                hints.get("rate-limit-remaining") == "0" or "retry-after" in hints
            ):
                raise TransientApiError(
                    f"{message}: API quota exhausted, retry later"
                ) from None
            raise VerificationError(message) from None
        except IncompleteRead:
            if request.get_method() != "GET" or attempt + 1 == API_READ_ATTEMPTS:
                raise VerificationError(
                    "GitHub Actions API request failed: IncompleteRead"
                ) from None
            _read_backoff(attempt, deadline)
            continue
        except (
            URLError,
            TimeoutError,
            OSError,
            json.JSONDecodeError,
        ) as exc:
            raise VerificationError(
                f"GitHub Actions API request failed: {type(exc).__name__}"
            ) from exc


def _iter_json_pages(
    url: str, token: str, *, deadline: float | None = None
) -> Iterator[list[dict]]:
    """Yield API pages; errors and malformed pages must never become evidence."""
    next_url: str | None = url
    origin = urlsplit(url)[:2]
    visited: set[str] = set()
    # Preserve the existing 2,000-row ceiling for jobs with smaller responses.
    max_pages = (
        MAX_API_PAGES * (100 // JOBS_PER_PAGE)
        if urlsplit(url).path.endswith("/jobs")
        else MAX_API_PAGES
    )
    while next_url:
        if next_url in visited:
            raise VerificationError("GitHub Actions API pagination repeated a page URL")
        if len(visited) >= max_pages:
            raise VerificationError(
                f"GitHub Actions API pagination exceeded {max_pages} pages"
            )
        visited.add(next_url)
        _require_time_remaining(deadline)
        if urlsplit(next_url)[:2] != origin:
            raise VerificationError("GitHub Actions API pagination changed origin")
        request = Request(
            next_url,
            headers={
                "Accept": "application/vnd.github+json",
                "Authorization": f"Bearer {token}",
                "X-GitHub-Api-Version": "2022-11-28",
            },
        )
        body, link_header = _read_json_page(request, deadline)
        if not isinstance(body, dict):
            raise VerificationError("GitHub Actions API returned a non-object response")
        # Run endpoints wrap results in workflow_runs; job endpoints use jobs.
        key = "workflow_runs" if "workflow_runs" in body else "jobs"
        page_rows = body.get(key)
        if not isinstance(page_rows, list) or any(
            not isinstance(row, dict) for row in page_rows
        ):
            raise VerificationError(
                f"GitHub Actions API response has no valid {key} array"
            )
        yield page_rows
        next_url = None
        for part in link_header.split(","):
            match = re.match(r'\s*<([^>]+)>\s*;\s*rel="next"', part)
            if match:
                next_url = match.group(1)
                if urlsplit(next_url)[:2] != origin:
                    raise VerificationError(
                        "GitHub Actions API pagination changed origin"
                    )
                break


def _json_pages(url: str, token: str, *, deadline: float | None = None) -> list[dict]:
    """Read every API page; errors and malformed pages must never become evidence."""
    return [
        row for page in _iter_json_pages(url, token, deadline=deadline) for row in page
    ]


def verify_successful_service_ci(
    service: str, sha: str, repository: str, token: str, api_url: str
) -> tuple[str, int]:
    if not re.fullmatch(r"openbank-[a-z0-9-]+", service):
        raise VerificationError("invalid service name")
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise VerificationError("invalid source SHA")
    if not re.fullmatch(r"[^/]+/[^/]+", repository):
        raise VerificationError("invalid repository")
    if not token:
        raise VerificationError("GitHub token is unavailable")

    base = api_url.rstrip("/") + "/"
    encoded_repo = "/".join(repository.split("/"))
    query = urlencode({"branch": "main", "head_sha": sha, "per_page": 100})
    runs_url = urljoin(
        base,
        f"repos/{encoded_repo}/actions/workflows/services-ci.yml/runs?{query}",
    )
    runs = _json_pages(runs_url, token)
    candidates = [
        run
        for run in runs
        if run.get("head_sha") == sha
        and run.get("head_branch") == "main"
        and run.get("event") in {"push", "workflow_dispatch"}
        and run.get("status") == "completed"
        and run.get("conclusion") == "success"
        and isinstance(run.get("id"), int)
        and isinstance(run.get("run_attempt"), int)
        and run.get("run_attempt", 0) > 0
    ]
    expected = {
        "all-green",
        f"build ({service}) / {service} (build)",
        f"build ({service}) / {service} (contract)",
    }
    for run in candidates:
        run_id = run["id"]
        attempt = run["run_attempt"]
        jobs_query = urlencode({"per_page": JOBS_PER_PAGE})
        jobs_url = urljoin(
            base,
            f"repos/{encoded_repo}/actions/runs/{run_id}/attempts/{attempt}/jobs?{jobs_query}",
        )
        jobs = _json_pages(jobs_url, token)
        observed: dict[str, list[str | None]] = {}
        for job in jobs:
            name = job.get("name")
            if name in expected:
                observed.setdefault(name, []).append(job.get("conclusion"))
        if set(observed) == expected and all(
            value == ["success"] for value in observed.values()
        ):
            return str(run_id), attempt
    raise VerificationError(
        f"no successful exact-main Services CI attempt proves {service} build and contract for {sha}"
    )


def verify_successful_services_ci(
    candidates: dict[str, str], repository: str, token: str, api_url: str
) -> dict[str, dict[str, str | int]]:
    """Batch form of verify_successful_service_ci: same proof, one jobs fetch per run.

    `candidates` maps each service to the SHA its Pact version is (equivalent to). The
    per-service form re-lists every job of the run for every service; at 20 jobs a page
    that is ~45 s per service, so a 12-service reconcile spent its whole 10-minute job
    budget here and was cancelled before deploying anything. The verdict per service is
    unchanged: a completed successful main run at exactly that SHA whose attempt has
    all-green plus this service's build and contract jobs, each exactly once and green.
    Services that no run proves are simply absent from the result.
    """
    if not isinstance(candidates, dict) or not candidates:
        raise VerificationError("invalid candidate map")
    for service, sha in candidates.items():
        if not isinstance(service, str) or not re.fullmatch(r"openbank-[a-z0-9-]+", service):
            raise VerificationError("invalid service name")
        if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-f]{40}", sha):
            raise VerificationError("invalid source SHA")
    if not re.fullmatch(r"[^/]+/[^/]+", repository):
        raise VerificationError("invalid repository")
    if not token:
        raise VerificationError("GitHub token is unavailable")

    base = api_url.rstrip("/") + "/"
    by_sha: dict[str, set[str]] = {}
    for service, sha in candidates.items():
        by_sha.setdefault(sha, set()).add(service)
    proven: dict[str, dict[str, str | int]] = {}
    for sha in sorted(by_sha):
        pending = set(by_sha[sha])
        query = urlencode({"branch": "main", "head_sha": sha, "per_page": 100})
        runs_url = urljoin(
            base, f"repos/{repository}/actions/workflows/services-ci.yml/runs?{query}"
        )
        for run in _json_pages(runs_url, token):
            if not pending:
                break
            if not (
                run.get("head_sha") == sha
                and run.get("head_branch") == "main"
                and run.get("event") in {"push", "workflow_dispatch"}
                and run.get("status") == "completed"
                and run.get("conclusion") == "success"
                and isinstance(run.get("id"), int)
                and isinstance(run.get("run_attempt"), int)
                and run.get("run_attempt", 0) > 0
            ):
                continue
            run_id = run["id"]
            attempt = run["run_attempt"]
            jobs_query = urlencode({"per_page": JOBS_PER_PAGE})
            jobs_url = urljoin(
                base,
                f"repos/{repository}/actions/runs/{run_id}/attempts/{attempt}/jobs?{jobs_query}",
            )
            observed: dict[str, list[str | None]] = {}
            for job in _json_pages(jobs_url, token):
                name = job.get("name")
                if isinstance(name, str):
                    observed.setdefault(name, []).append(job.get("conclusion"))
            if observed.get("all-green") != ["success"]:
                continue
            for service in sorted(pending):
                if all(
                    observed.get(f"build ({service}) / {service} ({phase})") == ["success"]
                    for phase in ("build", "contract")
                ):
                    proven[service] = {"sha": sha, "run_id": str(run_id), "attempt": attempt}
                    pending.discard(service)
    return proven


def _jobs_prove_services(
    run: dict,
    services: set[str],
    repository: str,
    token: str,
    api_url: str,
    *,
    deadline: float | None = None,
) -> set[str]:
    """Fetch a workflow attempt once and identify each requested service with two green jobs."""
    run_id = run.get("id")
    attempt = run.get("run_attempt")
    if not isinstance(run_id, int) or not isinstance(attempt, int) or attempt < 1:
        return set()
    base = api_url.rstrip("/") + "/"
    jobs_query = urlencode({"per_page": JOBS_PER_PAGE})
    jobs_url = urljoin(
        base,
        f"repos/{repository}/actions/runs/{run_id}/attempts/{attempt}/jobs?{jobs_query}",
    )
    jobs = _json_pages(jobs_url, token, deadline=deadline)
    expected = {
        name
        for service in services
        for name in (
            f"build ({service}) / {service} (build)",
            f"build ({service}) / {service} (contract)",
        )
    }
    observed: dict[str, list[str | None]] = {}
    for job in jobs:
        name = job.get("name")
        if name in expected:
            observed.setdefault(name, []).append(job.get("conclusion"))
    metadata_jobs = [
        job
        for job in jobs
        if isinstance(job.get("name"), str)
        and job["name"].startswith("verification-metadata (")
    ]
    expected_metadata = _expected_verification_jobs(run, deadline=deadline)
    # No build file changed, so the source selected no metadata module and the matrix
    # was skipped whole. That is "nothing to verify", reported by the API as a single
    # skipped placeholder — not as an absent job. It counts as no metadata job ONLY
    # when the independently derived expectation is empty too; a placeholder beside an
    # expected shard, a second metadata job, or any other conclusion still refuses.
    if (
        expected_metadata == set()
        and len(metadata_jobs) == 1
        and UNEXPANDED_METADATA_JOB.fullmatch(metadata_jobs[0]["name"])
        and metadata_jobs[0].get("conclusion") == "skipped"
    ):
        metadata_jobs = []
    metadata_names = [job["name"] for job in metadata_jobs]
    # all-green also aggregates unrelated service builds, so its failure alone must
    # not erase valid per-service evidence. Its verification-metadata dependency is
    # different: metadata failures invalidate the build verification and must remain
    # blocking even when this service's build and contract children passed.
    metadata_green = (
        expected_metadata is not None
        and set(metadata_names) == expected_metadata
        and len(metadata_names) == len(set(metadata_names))
        and all(job.get("conclusion") == "success" for job in metadata_jobs)
        and all(metadata_names.count(name) == 1 for name in expected_metadata)
    )
    return {
        service
        for service in services
        if metadata_green
        and all(
            observed.get(f"build ({service}) / {service} ({phase})") == ["success"]
            for phase in ("build", "contract")
        )
    }


def _git_source(sha: str, path: str, deadline: float | None) -> str:
    return subprocess.run(
        ["git", "show", f"{sha}:{path}"],
        check=True,
        capture_output=True,
        text=True,
        timeout=_bounded_timeout(deadline, 30),
    ).stdout


def _workflow_job(source: str, job: str) -> str:
    match = re.search(
        rf"(?ms)^  {re.escape(job)}:\n.*?(?=^  [A-Za-z0-9_-]+:\n|\Z)", source
    )
    if match is None:
        raise VerificationError(f"source workflow has no {job} job")
    # Comments do not change the job's execution contract; every executable line does.
    return "\n".join(
        line
        for line in match.group().splitlines()
        if line.strip() and not line.lstrip().startswith("#")
    )


def _normalized_code(source: str) -> str:
    return "\n".join(
        line.strip()
        for line in source.splitlines()
        if line.strip() and not line.lstrip().startswith("#")
    )


def _detect_step(source: str) -> str:
    match = re.search(
        r"(?ms)^      - id: detect\n.*?(?=^      - |^  [A-Za-z0-9_-]+:\n|\Z)", source
    )
    if match is None:
        raise VerificationError("source workflow has no scope detection step")
    return _normalized_code(match.group())


def _metadata_job_contract(source: str) -> str:
    # Runner capacity and time budgets do not change matrix membership or the
    # verifier invocation. All other executable job lines remain part of the model.
    return "\n".join(
        line.strip()
        for line in _workflow_job(source, "verification-metadata").splitlines()
        if not re.match(r"\s*(timeout-minutes|max-parallel):", line)
    )


def _source_metadata_contract(
    sha: str, deadline: float | None
) -> tuple[str, bool] | None:
    """Recognize exact historical CI, without running historical source code.

    Support the original per-module/module-only contract and the sharded/shared-
    input contract. Unrelated jobs/steps and comments are not compared. A changed
    detector or verifier shape is unknown, never inferred from current job names.
    """
    root = Path(SCRIPT_DIR).parent.parent
    source = _git_source(sha, ".github/workflows/services-ci.yml", deadline)
    current = (root / ".github/workflows/services-ci.yml").read_text()
    expected = _metadata_job_contract(current)
    legacy = (
        expected.replace("matrix.shard.label", "matrix.module")
        .replace(
            "shard: ${{ fromJSON(needs.changes.outputs.verification-shards-json) }}",
            "module: ${{ fromJSON(needs.changes.outputs.verification-modules-json) }}",
        )
        .replace("matrix.shard.modules", "matrix.module")
    )
    actual = _metadata_job_contract(source)
    if actual == expected:
        style = "shard"
    elif actual == legacy:
        style = "module"
    else:
        return None
    changes = _workflow_job(source, "changes")
    outputs = ["verification-modules", "verification-modules-json"]
    if style == "shard":
        outputs.append("verification-shards-json")
    for output in outputs:
        bindings = re.findall(rf"(?m)^      {re.escape(output)}: (.+)$", changes)
        if bindings != ["${{ steps.detect.outputs." + output + " }}"]:
            return None
    detect = _detect_step(source)
    # Normalize only the reviewed sharding output addition to the original inline detector.
    legacy_detect = detect.replace(
        'VERIFICATION=$(printf \'%s\\n\' "${FILES:-}" | python3 .github/scripts/derive-verification-modules.py)\nprintf \'%s\\n\' "$VERIFICATION" >> "$GITHUB_OUTPUT"\nprintf \'%s\\n\' "$VERIFICATION" | python3 .github/scripts/shard-verification-modules.py >> "$GITHUB_OUTPUT"',
        'printf \'%s\\n\' "${FILES:-}" | python3 .github/scripts/derive-verification-modules.py >> "$GITHUB_OUTPUT"',
    )
    if detect == _detect_step(current):
        path = ".github/scripts/service-ci-select-modules.sh"
        if _git_source(sha, path, deadline) != (root / path).read_text():
            return None
    elif (
        hashlib.sha256(legacy_detect.encode()).hexdigest()
        != "09c5ceb2cbafbce2ef1d0bece05d0dbf94d25c477365051f449b7ace52301286"
    ):
        # Reviewed inline detector from Services CI immediately before #13579.
        return None
    path = ".github/scripts/derive-verification-modules.py"
    deriver = _git_source(sha, path, deadline)
    if deriver == (root / path).read_text():
        shared = True
    elif (
        hashlib.sha256(deriver.encode()).hexdigest()
        == "d44bc6d1374351c82da82541cdb84efb7e1049a895641d2efa4498c0d876d446"
    ):
        # Original derivation selects only root module build files, not shared inputs.
        shared = False
    else:
        return None
    if style == "shard":
        path = ".github/scripts/shard-verification-modules.py"
        if _git_source(sha, path, deadline) != (root / path).read_text():
            return None
    return style, shared


def _expected_verification_jobs(
    run: dict, *, deadline: float | None = None
) -> set[str] | None:
    """Reproduce the recognized exact-source metadata jobs and module inventory."""
    sha = run.get("head_sha")
    if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-f]{40}", sha):
        return None
    try:
        contract = _source_metadata_contract(sha, deadline)
        if contract is None:
            return None
        style, shared = contract
        if run.get("event") != "push":
            # Both recognized dispatch selectors emit no changed files.
            return set()
        changed = subprocess.run(
            ["git", "diff", "--name-only", f"{sha}^", sha],
            check=True,
            capture_output=True,
            text=True,
            timeout=_bounded_timeout(deadline, 30),
        ).stdout.splitlines()
        if shared:
            paths = subprocess.run(
                ["git", "ls-tree", "-r", "--name-only", sha],
                check=True,
                capture_output=True,
                text=True,
                timeout=_bounded_timeout(deadline, 30),
            ).stdout.splitlines()
            deriver = runpy.run_path(
                os.path.join(SCRIPT_DIR, "derive-verification-modules.py")
            )
            # Only materialize the source revision's module inventory, never its code.
            with tempfile.TemporaryDirectory(prefix="reconcile-metadata-") as directory:
                root = Path(directory)
                for path in paths:
                    if re.fullmatch(r"openbank-[^/]+/build\.gradle\.kts", path):
                        target = root / path
                        target.parent.mkdir()
                        target.touch()
                modules = deriver["modules_from"](changed, root)
        else:
            modules = sorted(
                {
                    match.group(1)
                    for path in changed
                    if (
                        match := re.fullmatch(
                            r"(openbank-[^/]+)/build\.gradle\.kts", path
                        )
                    )
                }
            )
        if style == "module":
            return {f"verification-metadata ({module})" for module in modules}
        sharder = runpy.run_path(
            os.path.join(SCRIPT_DIR, "shard-verification-modules.py")
        )
        return {
            f"verification-metadata ({shard['label']})"
            for shard in sharder["shards"](modules)
        }
    except (OSError, subprocess.SubprocessError, VerificationError):
        return None


@functools.lru_cache(maxsize=1)
def _global_input_dirs() -> list[str]:
    """The directories every Gradle service's equivalence proof requires byte-equal.

    Read from the comparator itself so the two cannot drift; unreadable means no
    prefilter (the full proof still runs), never a guess.
    """
    try:
        text = Path(SCRIPT_DIR, "pact-version-tree-equivalent.sh").read_text()
    except OSError:
        return []
    match = re.search(r"(?m)^GLOBAL_IN_SCOPE_DIRS=\(([^)]*)\)", text)
    return match.group(1).split() if match else []


def _tree_ids(rev: str, dirs: list[str], deadline: float | None) -> list[str] | None:
    result = subprocess.run(
        ["git", "rev-parse", "-q", *[f"{rev}:{d}" for d in dirs]],
        check=False,
        capture_output=True,
        text=True,
        timeout=_bounded_timeout(deadline, 30),
    )
    ids = result.stdout.split()
    return ids if result.returncode == 0 and len(ids) == len(dirs) else None


def _global_build_inputs_differ(
    source_sha: str, target_sha: str, *, deadline: float | None = None
) -> bool:
    """True only when both trees are readable and a shared Gradle build input differs.

    pact-version-tree-equivalent.sh refuses any Gradle service whose shared build
    input directories differ, including golden runtime inputs. One cheap rev-parse per
    run replaces a ~1 s comparator process per (run, service). A missing directory
    in the historical commit or any other unreadable input returns False: run the full proof.
    """
    dirs = _global_input_dirs()
    if not dirs:
        return False
    try:
        old = _tree_ids(source_sha, dirs, deadline)
        new = _tree_ids(target_sha, dirs, deadline)
    except (OSError, subprocess.TimeoutExpired):
        return False
    return old is not None and new is not None and old != new


def _is_gradle_module(service: str, sha: str, *, deadline: float | None = None) -> bool:
    try:
        return (
            subprocess.run(
                ["git", "cat-file", "-e", f"{sha}:{service}/build.gradle.kts"],
                check=False,
                capture_output=True,
                timeout=_bounded_timeout(deadline, 30),
            ).returncode
            == 0
        )
    except (OSError, subprocess.TimeoutExpired):
        return True  # unknown: do not take the shortcut


def _is_ancestor(
    source_sha: str, target_sha: str, *, deadline: float | None = None
) -> bool:
    try:
        return (
            subprocess.run(
                ["git", "merge-base", "--is-ancestor", source_sha, target_sha],
                check=False,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=_bounded_timeout(deadline, 30),
            ).returncode
            == 0
        )
    except (OSError, subprocess.TimeoutExpired):
        return False


def _tree_equivalent(
    service: str,
    source_sha: str,
    target_sha: str,
    *,
    deadline: float | None = None,
) -> bool:
    comparator = os.path.join(SCRIPT_DIR, "pact-version-tree-equivalent.sh")
    try:
        return (
            subprocess.run(
                ["bash", comparator, service, source_sha, target_sha],
                check=False,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=_bounded_timeout(deadline, 30),
            ).returncode
            == 0
        )
    except (OSError, subprocess.TimeoutExpired):
        return False


def _push_might_build_service(
    service: str, sha: str, *, deadline: float | None = None
) -> bool:
    """Avoid Actions jobs API requests for unrelated docs-only main pushes.

    Services CI is push-path-scoped. If this commit's complete build-input tree for
    the service is unchanged from its first parent, the push matrix could not have
    selected it. Unknown diffs and workflow/Pact edits stay eligible.
    """
    try:
        parent = subprocess.run(
            ["git", "rev-parse", "--verify", f"{sha}^"],
            check=True,
            capture_output=True,
            text=True,
            timeout=_bounded_timeout(deadline, 30),
        ).stdout.strip()
        changed = subprocess.run(
            ["git", "diff", "--name-only", parent, sha],
            check=True,
            capture_output=True,
            text=True,
            timeout=_bounded_timeout(deadline, 30),
        ).stdout.splitlines()
    except (OSError, subprocess.SubprocessError):
        return True
    if any(path.startswith((".github/", "pacts/")) for path in changed):
        return True
    return not _tree_equivalent(service, parent, sha, deadline=deadline)


def _exact_pact_exists(
    service: str, sha: str, *, deadline: float | None = None
) -> bool:
    """Probe this exact Pact version; never ask latest/main or wait for a moving version."""
    probe = os.path.join(SCRIPT_DIR, "probe-pact-version.sh")
    env = os.environ.copy()
    env.update({"EVENT_NAME": "push", "PACT_WAIT_PER_SERVICE_SECONDS": "0"})
    try:
        result = subprocess.run(
            ["bash", probe, service, sha],
            check=False,
            capture_output=True,
            text=True,
            env=env,
            timeout=_bounded_timeout(deadline, 30),
        )
    except (OSError, subprocess.TimeoutExpired):
        return False
    return result.returncode == 0 and result.stdout.strip() == "yes"


def _names_no_committed_pact(
    service: str, sha: str, *, deadline: float | None = None
) -> bool:
    """True only when no committed pact at `sha` names `service` as consumer or provider.

    `pacts/` is the complete contract set (pact-drift-check regenerates it from every
    `@Pact` annotation and fails on an orphan or an uncommitted pact). A service it never
    names has no contract to verify, so Services CI publishes no Pact version for it
    ("not a consumer of any contract", "owns no provider Pact tests") and the exact-version
    rule below can never be met once any build input moves. That deadlocked
    openbank-anacredit-service on every reconcile tick from 2026-11-14. Every git or JSON
    failure answers False, which keeps the exact-version requirement.
    """
    try:
        listing = subprocess.run(
            ["git", "ls-tree", "-r", "--name-only", sha, "--", "pacts/"],
            check=True,
            capture_output=True,
            text=True,
            timeout=_bounded_timeout(deadline, 30),
        ).stdout.splitlines()
    except (OSError, subprocess.SubprocessError):
        return False
    files = [path for path in listing if path.endswith(".json")]
    if not files:
        # A tree with no pacts at all is not evidence of anything; it is a broken checkout.
        return False
    for path in files:
        try:
            doc = json.loads(_git_source(sha, path, deadline))
        except (OSError, subprocess.SubprocessError, json.JSONDecodeError):
            return False
        if not isinstance(doc, dict):
            return False
        names = {
            ((doc.get(role) or {}) if isinstance(doc.get(role), dict) else {}).get("name")
            for role in ("consumer", "provider")
        }
        if service in names:
            return False
    return True


def _candidate_service(
    service: str,
    sha: str,
    tip_sha: str,
    is_push: bool,
    deadline: float | None,
    skip_gradle: bool = False,
    gradle_cache: dict[str, bool] | None = None,
) -> bool:
    if skip_gradle:
        # A shared Gradle build input differs, so the comparator would refuse every
        # Gradle module: skip the ~1 s process per (run, service).
        cache = gradle_cache if gradle_cache is not None else {}
        if service not in cache:
            cache[service] = _is_gradle_module(service, tip_sha, deadline=deadline)
        if cache[service]:
            return False
    if is_push and not _push_might_build_service(service, sha, deadline=deadline):
        return False
    return _tree_equivalent(service, sha, tip_sha, deadline=deadline)


def _candidate_services(
    services: list[str],
    sha: str,
    tip_sha: str,
    is_push: bool,
    deadline: float | None,
    skip_gradle: bool = False,
    gradle_cache: dict[str, bool] | None = None,
) -> set[str]:
    """Run the per-service git comparators for one run concurrently.

    Each comparator is an independent read-only git subprocess costing seconds, and a
    reconcile batch evaluates a dozen services per candidate run; done serially that
    exceeded RECONCILE_RESOLUTION_SECONDS (#13587). The verdict per service is unchanged.
    """
    with ThreadPoolExecutor(max_workers=CANDIDATE_WORKERS) as pool:
        verdicts = pool.map(
            lambda service: _candidate_service(
                service, sha, tip_sha, is_push, deadline, skip_gradle, gradle_cache
            ),
            services,
        )
        return {service for service, ok in zip(services, verdicts, strict=True) if ok}


def resolve_reconcile_service_source(
    service: str, tip_sha: str, repository: str, token: str, api_url: str
) -> tuple[str, str, int]:
    resolved = resolve_reconcile_service_sources(
        [service], tip_sha, repository, token, api_url
    )
    source = resolved[service]
    return source["sha"], source["run_id"], source["attempt"]


def resolve_reconcile_service_sources(
    services: list[str], tip_sha: str, repository: str, token: str, api_url: str
) -> dict[str, dict[str, str | int]]:
    """Resolve exact historical Sources CI/Pact versions for a batch of services.

    The workflow run listing is newest-first. Each selected source must be an ancestor
    of current main, have successful build+contract jobs for that service in one attempt,
    have an exact Pact version, and be tree-equivalent to the built image. Jobs are fetched
    once per candidate run for the entire pending service batch. A bad/incomplete candidate
    is skipped; API failures and inconsistent pagination are refusals.
    """
    if (
        not isinstance(services, list)
        or not services
        or any(
            not isinstance(service, str)
            or not re.fullmatch(r"openbank-[a-z0-9-]+", service)
            for service in services
        )
    ):
        raise VerificationError("invalid service list")
    if len(services) != len(set(services)):
        raise VerificationError("duplicate service in resolver input")
    if not re.fullmatch(r"[0-9a-f]{40}", tip_sha):
        raise VerificationError("invalid current main SHA")
    if not re.fullmatch(r"[^/]+/[^/]+", repository):
        raise VerificationError("invalid repository")
    if not token:
        raise VerificationError("GitHub token is unavailable")

    base = api_url.rstrip("/") + "/"
    deadline = time.monotonic() + RECONCILE_RESOLUTION_SECONDS
    query = urlencode({"branch": "main", "per_page": 100})
    runs_url = urljoin(
        base, f"repos/{repository}/actions/workflows/services-ci.yml/runs?{query}"
    )
    pending = set(services)
    resolved: dict[str, dict[str, str | int]] = {}
    ancestor_cache: dict[str, bool] = {}
    gradle_cache: dict[str, bool] = {}
    newest_seen: str | None = None
    try:
        for page in _iter_json_pages(runs_url, token, deadline=deadline):
            for run in page:
                _require_time_remaining(deadline)
                created_at = run.get("created_at")
                if not isinstance(created_at, str):
                    raise VerificationError(
                        "Services CI run is missing its creation timestamp"
                    )
                if newest_seen is not None and created_at > newest_seen:
                    raise VerificationError(
                        "Services CI run pagination is not newest-first"
                    )
                newest_seen = created_at
                sha = run.get("head_sha")
                if (
                    run.get("head_branch") != "main"
                    or run.get("event") not in {"push", "workflow_dispatch"}
                    or run.get("status") != "completed"
                    or not isinstance(sha, str)
                    or not re.fullmatch(r"[0-9a-f]{40}", sha)
                ):
                    continue
                if sha not in ancestor_cache:
                    ancestor_cache[sha] = _is_ancestor(sha, tip_sha, deadline=deadline)
                if not ancestor_cache[sha]:
                    continue
                _require_time_remaining(deadline)
                candidates = _candidate_services(
                    sorted(pending),
                    sha,
                    tip_sha,
                    run.get("event") == "push",
                    deadline,
                    skip_gradle=_global_build_inputs_differ(sha, tip_sha, deadline=deadline),
                    gradle_cache=gradle_cache,
                )
                if not candidates:
                    continue
                successful = _jobs_prove_services(
                    run, candidates, repository, token, api_url, deadline=deadline
                )
                for service in candidates & successful:
                    _require_time_remaining(deadline)
                    contract_free = False
                    if not _exact_pact_exists(service, sha, deadline=deadline):
                        # No Pact version: acceptable ONLY for a service no committed pact
                        # names. The gate re-asks the broker for its integrations right
                        # before the verdict, so a contract registered since cannot ride on
                        # this answer.
                        # Both revisions: `pacts/` is not a build input of the service, so
                        # tree equivalence says nothing about a pact added after `sha`.
                        if not (
                            _names_no_committed_pact(service, sha, deadline=deadline)
                            and _names_no_committed_pact(service, tip_sha, deadline=deadline)
                        ):
                            continue
                        contract_free = True
                    _require_time_remaining(deadline)
                    resolved[service] = {
                        "sha": sha,
                        "run_id": str(run["id"]),
                        "attempt": run["run_attempt"],
                    }
                    if contract_free:
                        resolved[service]["contract_free"] = True
                    pending.remove(service)
                if not pending:
                    return resolved
    except ResolutionBudgetExceeded as exc:
        # Only the budget is a per-service fact; every other VerificationError (an API or
        # pagination failure) still means the evidence was not read and refuses the batch.
        raise UnresolvedServicesError(
            f"{exc} before a source was found for {', '.join(sorted(pending))}",
            resolved,
            sorted(pending),
            budget_exhausted=True,
        ) from exc
    missing = ", ".join(sorted(pending))
    raise UnresolvedServicesError(
        f"no successful main Services CI build+contract with exact Pact versions and "
        f"tree-equivalent inputs found for {missing} at {tip_sha}",
        resolved,
        sorted(pending),
    )


def main() -> int:
    if len(sys.argv) == 3 and sys.argv[1] == "--verify-services":
        try:
            candidates = json.loads(sys.argv[2])
            proven = verify_successful_services_ci(
                candidates,
                os.environ.get("GITHUB_REPOSITORY", ""),
                os.environ.get("GH_TOKEN", ""),
                os.environ.get("GITHUB_API_URL", "https://api.github.com"),
            )
        except TransientApiError as exc:
            print(f"::warning::exact Services CI verification not evaluated: {exc}", file=sys.stderr)
            return 4
        except (json.JSONDecodeError, VerificationError) as exc:
            print(f"::error::exact Services CI verification failed: {exc}", file=sys.stderr)
            return 1
        print(json.dumps(proven, sort_keys=True))
        return 0
    if len(sys.argv) >= 4 and sys.argv[1] == "--names-no-committed-pact":
        # Exit 0 only when no committed pact at EVERY given sha names the service.
        service, shas = sys.argv[2], sys.argv[3:]
        if not re.fullmatch(r"openbank-[a-z0-9-]+", service) or not all(
            re.fullmatch(r"[0-9a-f]{40}", sha) for sha in shas
        ):
            return 2
        return 0 if all(_names_no_committed_pact(service, sha) for sha in shas) else 1
    if len(sys.argv) == 4 and sys.argv[1] == "--resolve-reconcile-sources":
        try:
            services = json.loads(sys.argv[2])
            resolved = resolve_reconcile_service_sources(
                services,
                sys.argv[3],
                os.environ.get("GITHUB_REPOSITORY", ""),
                os.environ.get("GH_TOKEN", ""),
                os.environ.get("GITHUB_API_URL", "https://api.github.com"),
            )
        except UnresolvedServicesError as exc:
            # Exit 3 = a per-service refusal with the proven remainder on stdout. Exit 1 stays
            # reserved for "the evidence could not be read", which must refuse everything.
            print(f"::error::reconcile source refused: {exc}", file=sys.stderr)
            print(
                json.dumps(
                    {
                        "resolved": exc.resolved,
                        "unresolved": exc.missing,
                        "budget_exhausted": exc.budget_exhausted,
                    },
                    sort_keys=True,
                )
            )
            return 3
        except TransientApiError as exc:
            # Exit 4 = the evidence could not be read for quota reasons: refuse, but as "retry
            # later", never as "no source" (which reads like a fact about the services).
            print(f"::warning::reconcile source not evaluated: {exc}", file=sys.stderr)
            return 4
        except (json.JSONDecodeError, VerificationError) as exc:
            print(f"::error::reconcile source refused: {exc}", file=sys.stderr)
            return 1
        print(json.dumps(resolved, sort_keys=True))
        return 0
    if len(sys.argv) == 4 and sys.argv[1] == "--resolve-reconcile-source":
        try:
            sha, run_id, attempt = resolve_reconcile_service_source(
                sys.argv[2],
                sys.argv[3],
                os.environ.get("GITHUB_REPOSITORY", ""),
                os.environ.get("GH_TOKEN", ""),
                os.environ.get("GITHUB_API_URL", "https://api.github.com"),
            )
        except VerificationError as exc:
            print(f"::error::reconcile source refused: {exc}", file=sys.stderr)
            return 1
        print(
            json.dumps(
                {"sha": sha, "run_id": run_id, "attempt": attempt}, sort_keys=True
            )
        )
        return 0
    if len(sys.argv) != 3:
        print(
            "usage: verify-successful-service-ci.py <service> <sha> | "
            "--resolve-reconcile-source <service> <current-main-sha> | "
            "--resolve-reconcile-sources <services-json> <current-main-sha> | "
            "--verify-services <service-to-sha-json>",
            file=sys.stderr,
        )
        return 2
    try:
        run_id, attempt = verify_successful_service_ci(
            sys.argv[1],
            sys.argv[2],
            os.environ.get("GITHUB_REPOSITORY", ""),
            os.environ.get("GH_TOKEN", ""),
            os.environ.get("GITHUB_API_URL", "https://api.github.com"),
        )
    except VerificationError as exc:
        print(f"::error::reconcile source refused: {exc}", file=sys.stderr)
        return 1
    print(f"verified Services CI run {run_id} attempt {attempt}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
