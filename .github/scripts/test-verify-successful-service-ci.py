# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""Fixture tests for exact-main Services CI provenance used by reconcile."""

from __future__ import annotations

import importlib.util
import io
from http.client import IncompleteRead
import json
import subprocess
import unittest
from pathlib import Path
from unittest.mock import patch
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, urlsplit

SCRIPT = Path(__file__).with_name("verify-successful-service-ci.py")
SPEC = importlib.util.spec_from_file_location("verify_services_ci_source", SCRIPT)
assert SPEC and SPEC.loader
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)

SHA = "a" * 40
SERVICE = "openbank-pension-service"
REPOSITORY = "JiRaska/open-bank-oss"
RUN_ID = 12345
ATTEMPT = 2


class FixtureResponse(io.BytesIO):
    def __init__(self, value: dict, headers: dict[str, str] | None = None):
        super().__init__(json.dumps(value).encode())
        self.headers = headers or {}

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        self.close()


def run_fixture(**overrides):
    run = {
        "id": RUN_ID,
        "run_attempt": ATTEMPT,
        "head_sha": SHA,
        "head_branch": "main",
        "event": "push",
        "status": "completed",
        "conclusion": "success",
    }
    run.update(overrides)
    return run


def job_fixture(service: str = SERVICE) -> dict:
    return {
        "jobs": [
            {"name": "all-green", "conclusion": "success"},
            {"name": f"build ({service}) / {service} (build)", "conclusion": "success"},
            {
                "name": f"build ({service}) / {service} (contract)",
                "conclusion": "success",
            },
            {"name": "build (other) / other (build)", "conclusion": "failure"},
        ]
    }


class VerifySuccessfulServiceCiTest(unittest.TestCase):
    def setUp(self):
        self.responses = {
            f"/repos/{REPOSITORY}/actions/workflows/services-ci.yml/runs": {
                "workflow_runs": [run_fixture()]
            },
            f"/repos/{REPOSITORY}/actions/runs/{RUN_ID}/attempts/{ATTEMPT}/jobs": job_fixture(),
        }

    def test_a_deferred_merge_batch_commit_is_never_evidence(self):
        # Shape of a run that left its builds to the batch tip: success, aggregate renamed, no builds.
        path = f"/repos/{REPOSITORY}/actions/runs/{RUN_ID}/attempts/{ATTEMPT}/jobs"
        deferred = [
            {"name": "service builds deferred to a later commit", "conclusion": "success"},
            {"name": f"Not selected (other, {SERVICE})", "conclusion": "skipped"},
        ]
        self.responses[path] = {"jobs": deferred}
        with self.assertRaises(MODULE.VerificationError):
            self.verify()
        # Each half refuses on its own: the build jobs without the aggregate prove nothing either.
        self.responses[path] = {"jobs": deferred[:1] + job_fixture()["jobs"][1:3]}
        with self.assertRaises(MODULE.VerificationError):
            self.verify()

    def verify(self):
        requested: list[str] = []

        def fake_urlopen(request, timeout):
            del timeout
            url = request.full_url
            requested.append(url)
            path = url.split("?", 1)[0].replace("https://api.github.test", "")
            value = self.responses.get(path)
            if value is None:
                raise AssertionError(f"unexpected API request: {url}")
            return FixtureResponse(value)

        with patch.object(MODULE, "urlopen", fake_urlopen):
            result = MODULE.verify_successful_service_ci(
                SERVICE, SHA, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        return result, requested

    def test_accepts_exact_successful_main_attempt_and_service_children(self):
        result, requested = self.verify()
        self.assertEqual(result, (str(RUN_ID), ATTEMPT))
        self.assertEqual(len(requested), 2)
        self.assertIn(f"head_sha={SHA}", requested[0])
        self.assertIn(f"attempts/{ATTEMPT}/jobs", requested[1])

    def test_rejects_wrong_sha_or_non_main_run(self):
        for overrides in (
            {"head_sha": "b" * 40},
            {"head_branch": "feature"},
            {"event": "schedule"},
        ):
            with self.subTest(overrides=overrides):
                self.responses[next(iter(self.responses))] = {
                    "workflow_runs": [run_fixture(**overrides)]
                }
                with self.assertRaises(MODULE.VerificationError):
                    self.verify()

    def test_rejects_missing_or_failed_exact_service_child(self):
        cases = [
            {
                "jobs": [
                    job
                    for job in job_fixture()["jobs"]
                    if "(contract)" not in job["name"]
                ]
            },
            {
                "jobs": [
                    {**job, "conclusion": "failure"}
                    if "(contract)" in job["name"]
                    else job
                    for job in job_fixture()["jobs"]
                ]
            },
            {
                "jobs": job_fixture()["jobs"]
                + [
                    {
                        "name": f"build ({SERVICE}) / {SERVICE} (contract)",
                        "conclusion": "success",
                    }
                ]
            },
        ]
        for value in cases:
            with self.subTest(value=value):
                self.responses[next(reversed(self.responses))] = value
                with self.assertRaises(MODULE.VerificationError):
                    self.verify()

    def test_api_failure_is_not_evidence(self):
        def fail_urlopen(_request, timeout):
            del timeout
            raise URLError("unavailable")

        with (
            patch.object(MODULE, "urlopen", fail_urlopen),
            self.assertRaises(MODULE.VerificationError),
        ):
            MODULE.verify_successful_service_ci(
                SERVICE, SHA, REPOSITORY, "fixture-token", "https://api.github.test"
            )

    def test_http_failure_reports_safe_status_and_quota_without_accepting_evidence(self):
        endpoint = f"/repos/{REPOSITORY}/actions/workflows/services-ci.yml/runs"
        for status in (401, 403, 429, 502):
            with self.subTest(status=status):
                error = HTTPError(
                    "https://api.github.test" + endpoint + "?secret=query-secret",
                    status,
                    "reason-secret",
                    {
                        "X-RateLimit-Remaining": "0",
                        "X-RateLimit-Reset": "1793217600",
                        "Retry-After": "60",
                        "Authorization": "header-secret",
                    },
                    io.BytesIO(b"body-secret"),
                )
                with patch.object(MODULE, "urlopen", side_effect=error) as request:
                    with self.assertRaises(MODULE.VerificationError) as caught:
                        MODULE._json_pages(
                            "https://api.github.test" + endpoint + "?secret=query-secret",
                            "fixture-token",
                        )
                message = str(caught.exception)
                self.assertIn(endpoint, message)
                self.assertIn(f"HTTP {status}", message)
                self.assertIn("rate-limit-remaining=0", message)
                self.assertIn("rate-limit-reset=1793217600", message)
                self.assertIn("retry-after=60", message)
                for secret in ("query-secret", "reason-secret", "header-secret", "body-secret", "fixture-token"):
                    self.assertNotIn(secret, message)
                self.assertEqual(request.call_count, 1)

    def test_retries_same_second_page_without_duplicate_evidence(self):
        first = "https://api.github.test/jobs?per_page=20&page=1"
        second = "https://api.github.test/jobs?per_page=20&page=2"
        calls = []
        def respond(request, timeout):
            calls.append(request.full_url)
            if len(calls) == 1:
                return FixtureResponse({"jobs": [{"id": 1}]}, {"Link": f'<{second}>; rel="next"'})
            if len(calls) == 2:
                raise HTTPError(second, 502, "untrusted", {}, None)
            return FixtureResponse({"jobs": [{"id": 2}]})
        with patch.object(MODULE, "urlopen", respond), patch.object(MODULE.time, "sleep"):
            self.assertEqual(MODULE._json_pages(first, "fixture-token"), [{"id": 1}, {"id": 2}])
        self.assertEqual(calls, [first, second, second])

    def test_incomplete_body_retries_whole_page_and_exhausts_closed(self):
        class Truncated(FixtureResponse):
            def read(self):
                raise IncompleteRead(b'{"jobs": [', 100)
        with patch.object(MODULE, "urlopen", side_effect=lambda *a, **k: Truncated({})) as request, patch.object(MODULE.time, "sleep"):
            with self.assertRaises(MODULE.VerificationError):
                MODULE._json_pages("https://api.github.test/jobs", "fixture-token")
        self.assertEqual(request.call_count, 3)

    def test_transient_http_exhaustion_is_bounded_and_safe(self):
        error = HTTPError("https://api.github.test/jobs?secret=hidden", 502, "hidden", {}, None)
        with patch.object(MODULE, "urlopen", side_effect=error) as request, patch.object(MODULE.time, "sleep"):
            with self.assertRaisesRegex(MODULE.VerificationError, r"/jobs failed .*HTTP 502") as caught:
                MODULE._json_pages(error.url, "fixture-token")
        self.assertEqual(request.call_count, 3)
        self.assertNotIn("hidden", str(caught.exception))

    def test_retry_respects_resolution_deadline(self):
        error = HTTPError("https://api.github.test/jobs", 502, "reason", {}, None)
        with patch.object(MODULE, "urlopen", side_effect=error) as request, patch.object(MODULE.time, "monotonic", side_effect=[0, 0, 2]), patch.object(MODULE.time, "sleep") as sleep:
            with self.assertRaises(MODULE.VerificationError):
                MODULE._json_pages(error.url, "fixture-token", deadline=1)
        self.assertEqual(request.call_count, 1)
        sleep.assert_not_called()

    def test_incomplete_response_can_recover_without_using_partial_bytes(self):
        class Truncated(FixtureResponse):
            def read(self):
                raise IncompleteRead(b'{"jobs": [{"id": 999}]}', 100)
        with patch.object(MODULE, "urlopen", side_effect=[Truncated({}), FixtureResponse({"jobs": [{"id": 1}]})]), patch.object(MODULE.time, "sleep"):
            self.assertEqual(MODULE._json_pages("https://api.github.test/jobs", "fixture-token"), [{"id": 1}])

    def test_smaller_jobs_pages_keep_existing_row_capacity_and_fail_closed_at_limit(self):
        def respond(request, timeout):
            page = int(parse_qs(urlsplit(request.full_url).query)["page"][0])
            following = f'https://api.github.test/jobs?per_page=20&page={page + 1}'
            return FixtureResponse({"jobs": [{"id": page}]}, {"Link": f'<{following}>; rel="next"'})
        with patch.object(MODULE, "urlopen", respond):
            with self.assertRaisesRegex(MODULE.VerificationError, "exceeded 100 pages"):
                MODULE._json_pages("https://api.github.test/jobs?per_page=20&page=1", "fixture-token")

    def test_malformed_page_is_not_retried(self):
        with patch.object(MODULE, "urlopen", return_value=FixtureResponse({"jobs": "invalid"})) as request:
            with self.assertRaises(MODULE.VerificationError):
                MODULE._json_pages("https://api.github.test/jobs", "fixture-token")
        self.assertEqual(request.call_count, 1)

    def test_jobs_are_read_in_large_pages(self):
        _, requested = self.verify()
        self.assertEqual(parse_qs(urlsplit(requested[1]).query)["per_page"], ["100"])

    def test_unreadable_large_jobs_page_is_redone_small_without_mixing(self):
        url = "https://api.github.test/repos/o/r/actions/runs/1/attempts/1/jobs"
        for failure in (
            HTTPError(url, 502, "bad gateway", {}, None),
            TimeoutError(),
            URLError("reset"),
        ):
            requested = []

            def respond(request, timeout, failure=failure, requested=requested):
                del timeout
                query = parse_qs(urlsplit(request.full_url).query)
                requested.append((query["per_page"][0], query.get("page", ["1"])[0]))
                if query["per_page"] == ["100"]:
                    if "page" not in query:
                        following = f"{url}?per_page=100&page=2"
                        return FixtureResponse(
                            {"jobs": [{"id": 999}]}, {"Link": f'<{following}>; rel="next"'}
                        )
                    raise failure
                return FixtureResponse({"jobs": [{"id": 1}]})

            with (
                self.subTest(failure=type(failure).__name__),
                patch.object(MODULE, "urlopen", respond),
                patch.object(MODULE.time, "sleep"),
            ):
                # The row from the large page 1 must not survive into the small listing.
                self.assertEqual(MODULE._run_jobs(url, "fixture-token"), [{"id": 1}])
                self.assertEqual(requested[-1], ("20", "1"))

    def test_refusals_and_malformed_bodies_do_not_fall_back(self):
        url = "https://api.github.test/repos/o/r/actions/runs/1/attempts/1/jobs"
        for side_effect in (
            HTTPError(url, 403, "denied", {}, None),
            [FixtureResponse({"jobs": "invalid"})],
        ):
            with (
                self.subTest(side_effect=type(side_effect).__name__),
                patch.object(MODULE, "urlopen", side_effect=side_effect) as request,
                self.assertRaises(MODULE.VerificationError),
            ):
                MODULE._run_jobs(url, "fixture-token")
            self.assertEqual(request.call_count, 1)

    def test_small_page_failure_after_fallback_still_refuses(self):
        url = "https://api.github.test/repos/o/r/actions/runs/1/attempts/1/jobs"
        with (
            patch.object(MODULE, "urlopen", side_effect=TimeoutError()) as request,
            self.assertRaises(MODULE.VerificationError),
        ):
            MODULE._run_jobs(url, "fixture-token")
        self.assertEqual(request.call_count, 2)

    def test_http_failure_omits_untrusted_quota_headers(self):
        error = HTTPError("https://api.github.test/jobs", 403, "reason", {
            "X-RateLimit-Remaining": "header-secret\n::error::injected",
            "X-RateLimit-Reset": "9" * 13,
            "Retry-After": "tomorrow",
        }, io.BytesIO(b"body-secret"))
        with patch.object(MODULE, "urlopen", side_effect=error):
            with self.assertRaises(MODULE.VerificationError) as caught:
                MODULE._json_pages("https://api.github.test/jobs", "fixture-token")
        self.assertEqual(str(caught.exception), "GitHub Actions API /jobs failed (HTTP 403)")


    def test_pagination_cannot_send_token_to_another_origin(self):
        calls: list[str] = []

        def fake_urlopen(request, timeout):
            del timeout
            calls.append(request.full_url)
            return FixtureResponse(
                {"workflow_runs": []},
                {"Link": '<https://attacker.invalid/next?page=2>; rel="next"'},
            )

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            self.assertRaises(MODULE.VerificationError),
        ):
            MODULE._json_pages("https://api.github.test/runs?page=1", "fixture-token")
        self.assertEqual(len(calls), 1)

    def test_repeated_pagination_url_fails_closed(self):
        calls: list[str] = []
        first = "https://api.github.test/runs?page=1"
        second = "https://api.github.test/runs?page=2"

        def fake_urlopen(request, timeout):
            del timeout
            calls.append(request.full_url)
            next_url = second if request.full_url == first else first
            return FixtureResponse(
                {"workflow_runs": []}, {"Link": f'<{next_url}>; rel="next"'}
            )

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            self.assertRaisesRegex(MODULE.VerificationError, "repeated a page URL"),
        ):
            MODULE._json_pages(first, "fixture-token")
        self.assertEqual(calls, [first, second])

    def test_candidate_services_run_concurrently_with_unchanged_verdicts(self):
        import threading
        import time as _time

        services = [f"openbank-svc-{i}" for i in range(8)]
        barrier = threading.Barrier(len(services), timeout=5)

        def push_might(service, _sha, _tip, *, deadline=None):
            barrier.wait()  # deadlocks (BrokenBarrierError) if the probes run serially
            return service != "openbank-svc-1"

        def tree_equivalent(service, _a, _b, *, deadline=None):
            return service != "openbank-svc-2"

        with (
            patch.object(MODULE, "_push_might_build_service", push_might),
            patch.object(MODULE, "_tree_equivalent", tree_equivalent),
        ):
            got = MODULE._candidate_services(
                services, SHA, "b" * 40, True, _time.monotonic() + 60
            )
        self.assertEqual(
            got, set(services) - {"openbank-svc-1", "openbank-svc-2"}
        )

    def test_expired_resolver_budget_fails_before_api_call(self):
        with (
            patch.object(MODULE, "urlopen") as request,
            self.assertRaisesRegex(MODULE.VerificationError, "time budget"),
        ):
            MODULE._json_pages(
                "https://api.github.test/runs?page=1",
                "fixture-token",
                deadline=0,
            )
        request.assert_not_called()

    def test_invalid_input_fails_before_api_call(self):
        with self.assertRaises(MODULE.VerificationError):
            MODULE.verify_successful_service_ci(
                SERVICE,
                "not-a-sha",
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )


class VerifySuccessfulServicesCiBatchTest(unittest.TestCase):
    """The batch form proves exactly what the single form proves, in one jobs fetch."""

    OTHER = "openbank-ledger-service"

    def batch(self, candidates, jobs):
        requested: list[str] = []
        responses = {
            f"/repos/{REPOSITORY}/actions/workflows/services-ci.yml/runs": {
                "workflow_runs": [run_fixture()]
            },
            f"/repos/{REPOSITORY}/actions/runs/{RUN_ID}/attempts/{ATTEMPT}/jobs": {"jobs": jobs},
        }

        def fake_urlopen(request, timeout):
            del timeout
            requested.append(request.full_url)
            path = request.full_url.split("?", 1)[0].replace("https://api.github.test", "")
            value = responses.get(path)
            if value is None:
                raise AssertionError(f"unexpected API request: {request.full_url}")
            return FixtureResponse(value)

        with patch.object(MODULE, "urlopen", fake_urlopen):
            result = MODULE.verify_successful_services_ci(
                candidates, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        return result, requested

    def jobs_for(self, *services, contract="success", all_green="success"):
        jobs = [{"name": "all-green", "conclusion": all_green}]
        for service in services:
            jobs.append({"name": f"build ({service}) / {service} (build)", "conclusion": "success"})
            jobs.append(
                {"name": f"build ({service}) / {service} (contract)", "conclusion": contract}
            )
        return jobs

    def test_two_services_on_one_sha_cost_one_runs_and_one_jobs_request(self):
        result, requested = self.batch(
            {SERVICE: SHA, self.OTHER: SHA}, self.jobs_for(SERVICE, self.OTHER)
        )
        self.assertEqual(set(result), {SERVICE, self.OTHER})
        self.assertEqual(result[SERVICE], {"sha": SHA, "run_id": str(RUN_ID), "attempt": ATTEMPT})
        self.assertEqual(len(requested), 2)

    def test_unproven_service_is_absent_not_raised(self):
        result, _ = self.batch({SERVICE: SHA, self.OTHER: SHA}, self.jobs_for(SERVICE))
        self.assertEqual(set(result), {SERVICE})

    def test_red_contract_or_all_green_proves_nothing(self):
        result, _ = self.batch({SERVICE: SHA}, self.jobs_for(SERVICE, contract="failure"))
        self.assertEqual(result, {})
        result, _ = self.batch({SERVICE: SHA}, self.jobs_for(SERVICE, all_green="failure"))
        self.assertEqual(result, {})

    def test_duplicate_job_name_proves_nothing(self):
        jobs = self.jobs_for(SERVICE) + [
            {"name": f"build ({SERVICE}) / {SERVICE} (contract)", "conclusion": "success"}
        ]
        result, _ = self.batch({SERVICE: SHA}, jobs)
        self.assertEqual(result, {})

    def test_invalid_input_is_refused(self):
        for candidates in ({}, {"not-a-service": SHA}, {SERVICE: "abc"}):
            with self.assertRaises(MODULE.VerificationError):
                MODULE.verify_successful_services_ci(
                    candidates, REPOSITORY, "fixture-token", "https://api.github.test"
                )


class ResolveReconcileSourceTest(unittest.TestCase):
    TIP = "f" * 40
    OLDER = "a" * 40
    OLDEST = "b" * 40

    def run_record(self, run_id: int, sha: str, created: str, **overrides) -> dict:
        return {
            "id": run_id,
            "run_attempt": 1,
            "head_sha": sha,
            "head_branch": "main",
            "event": "push",
            "status": "completed",
            "conclusion": "success",
            "created_at": created,
            **overrides,
        }

    def test_push_prefilter_skips_inert_changes_and_keeps_unknown_inputs(self):
        scope = patch.object(MODULE, "_run_scope_parent", return_value="a" * 40)
        scope.start()
        self.addCleanup(scope.stop)
        parent = subprocess.CompletedProcess(
            args=[], returncode=0, stdout=f"{'a' * 40}\n", stderr=""
        )
        docs = subprocess.CompletedProcess(
            args=[], returncode=0, stdout="docs/operations.md\n", stderr=""
        )
        with (
            patch.object(MODULE.subprocess, "run", side_effect=[parent, docs]),
            patch.object(MODULE, "_tree_equivalent", return_value=True) as equivalent,
        ):
            self.assertFalse(MODULE._push_might_build_service(SERVICE, self.TIP, self.TIP))
        equivalent.assert_called_once_with(SERVICE, "a" * 40, self.TIP, deadline=None)

        workflow = subprocess.CompletedProcess(
            args=[],
            returncode=0,
            stdout=".github/workflows/services-ci.yml\n",
            stderr="",
        )
        with (
            patch.object(MODULE.subprocess, "run", side_effect=[parent, workflow]),
            patch.object(MODULE, "_tree_equivalent") as equivalent,
        ):
            self.assertTrue(MODULE._push_might_build_service(SERVICE, self.TIP, self.TIP))
        equivalent.assert_not_called()

        unknown = subprocess.CompletedProcess(
            args=[], returncode=0, stdout="unclassified/build-input.txt\n", stderr=""
        )
        with (
            patch.object(MODULE.subprocess, "run", side_effect=[parent, unknown]),
            patch.object(MODULE, "_tree_equivalent", return_value=False),
        ):
            self.assertTrue(MODULE._push_might_build_service(SERVICE, self.TIP, self.TIP))

    def test_batch_reads_jobs_once_for_multiple_reconcile_services(self):
        second_service = "openbank-ledger-service"
        run = self.run_record(
            37, self.OLDER, "2026-10-17T12:00:00Z", event="workflow_dispatch"
        )
        jobs = job_fixture()["jobs"][:3] + [
            {
                "name": f"build ({second_service}) / {second_service} (build)",
                "conclusion": "success",
            },
            {
                "name": f"build ({second_service}) / {second_service} (contract)",
                "conclusion": "success",
            },
        ]
        requested: list[str] = []

        def fake_urlopen(request, timeout):
            del timeout
            url = request.full_url
            requested.append(url)
            path = urlsplit(url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            if path.endswith("/runs/37/attempts/1/jobs"):
                return FixtureResponse({"jobs": jobs})
            raise AssertionError(f"unexpected API request: {url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", return_value=True),
        ):
            resolved = MODULE.resolve_reconcile_service_sources(
                [SERVICE, second_service],
                self.TIP,
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )

        self.assertEqual(resolved[SERVICE]["sha"], self.OLDER)
        self.assertEqual(resolved[second_service]["sha"], self.OLDER)
        self.assertEqual(len(requested), 2, "one run-list and one shared jobs request")

    def test_unproven_service_is_reported_by_name_with_its_proven_peers(self):
        """A complete run listing that proves some services yields a per-service refusal.

        The proven half travels with the error so the gate refuses only the named members;
        before, one never-built service stranded every proven peer in the reconcile batch.
        """
        unbuilt = "openbank-anacredit-service"
        run = self.run_record(
            38, self.OLDER, "2026-10-17T12:00:00Z", event="workflow_dispatch"
        )

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            if path.endswith("/runs/38/attempts/1/jobs"):
                return FixtureResponse({"jobs": job_fixture()["jobs"][:3]})
            raise AssertionError(f"unexpected API request: {request.full_url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", return_value=True),
            self.assertRaises(MODULE.UnresolvedServicesError) as caught,
        ):
            MODULE.resolve_reconcile_service_sources(
                [SERVICE, unbuilt],
                self.TIP,
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )

        self.assertEqual(caught.exception.missing, [unbuilt])
        self.assertEqual(set(caught.exception.resolved), {SERVICE})
        self.assertEqual(caught.exception.resolved[SERVICE]["sha"], self.OLDER)
        self.assertIsInstance(caught.exception, MODULE.VerificationError)

    def _select(self, run, jobs, services, **patches):
        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            return FixtureResponse({"jobs": jobs})

        checks = {
            "_expected_verification_jobs": lambda *_a, **_k: set(),
            "_is_ancestor": lambda *_a, **_k: True,
            "_tree_equivalent": lambda *_a, **_k: True,
            **patches,
        }
        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE.sys, "stderr", io.StringIO()),
            patch.object(MODULE, "_exact_pact_exists", side_effect=AssertionError("no broker")),
            patch.multiple(MODULE, **checks),
        ):
            return MODULE.select_reconcile_candidates(
                services, self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )

    def test_candidate_selection_applies_the_gate_proof_without_the_broker(self):
        """Only a finished run with this service's own green jobs at an equivalent tree counts."""
        other = "openbank-anacredit-service"
        done = self.run_record(41, self.OLDER, "2026-12-25T17:18:14Z", event="workflow_dispatch")
        jobs = job_fixture()["jobs"][:3]
        self.assertEqual(
            self._select(done, jobs, [SERVICE, other]),
            {"proven": [SERVICE], "unproven": [other], "not_reached": [], "not_built": []},
        )
        nothing = {"proven": [], "unproven": [SERVICE], "not_reached": [], "not_built": []}
        running = {**done, "status": "in_progress", "conclusion": None}
        self.assertEqual(self._select(running, jobs, [SERVICE]), nothing)
        self.assertEqual(self._select(done, jobs[:2], [SERVICE]), nothing)  # no contract job
        self.assertEqual(
            self._select(done, jobs, [SERVICE], _tree_equivalent=lambda *_a, **_k: False), nothing
        )
        self.assertEqual(
            self._select(done, jobs, [SERVICE], _is_ancestor=lambda *_a, **_k: False), nothing
        )

    def test_candidate_selection_calls_an_unfinished_search_not_reached(self):
        run = self.run_record(42, self.OLDER, "2026-12-25T17:18:14Z", event="workflow_dispatch")
        with patch.object(MODULE, "RECONCILE_REQUEST_BUDGET", 1):
            verdict = self._select(run, job_fixture()["jobs"][:3], [SERVICE])
        self.assertEqual(verdict["not_reached"], [SERVICE])
        self.assertEqual(verdict["proven"] + verdict["unproven"], [])

    def test_candidate_selection_reports_a_set_aside_service_as_not_reached(self):
        """Set aside for using too much time is not the same as searched and found absent."""
        other = "openbank-anacredit-service"
        third = "openbank-ledger-service"
        run = self.run_record(44, self.OLDER, "2026-12-25T17:18:14Z", event="workflow_dispatch")
        verdict = self._select(
            run,
            job_fixture()["jobs"][:3],
            [SERVICE, other, third],
            _is_starving=lambda name, *_a: name == other,
        )
        self.assertEqual(
            verdict,
            {"proven": [SERVICE], "unproven": [third], "not_reached": [other], "not_built": []},
        )

    def test_candidate_selection_never_searches_for_a_module_services_ci_cannot_build(self):
        """One such module read the jobs of every past run and starved the whole fleet."""
        renderer = "openbank-document-renderer"
        run = self.run_record(43, self.OLDER, "2026-12-25T17:18:14Z", event="workflow_dispatch")
        jobs = job_fixture()["jobs"][:3]
        asked: list[list[str]] = []
        real = MODULE._resolve_sources

        def spy(services, *args, **kwargs):
            asked.append(list(services))
            return real(services, *args, **kwargs)

        modules = {"_gradle_module_dirs": lambda *_a, **_k: frozenset({SERVICE})}
        verdict = self._select(run, jobs, [renderer, SERVICE], _resolve_sources=spy, **modules)
        self.assertEqual(
            verdict,
            {"proven": [SERVICE], "unproven": [], "not_reached": [], "not_built": [renderer]},
        )
        self.assertEqual(asked, [[SERVICE]])
        self.assertEqual(self._select(run, jobs, [renderer], **modules)["not_built"], [renderer])

    def test_candidate_selection_refuses_to_guess_when_the_api_fails(self):
        with (
            patch.object(MODULE, "urlopen", side_effect=URLError("down")),
            patch.object(MODULE, "_read_backoff"),
            patch.object(MODULE.sys, "stderr", io.StringIO()),
            self.assertRaises(MODULE.VerificationError) as caught,
        ):
            MODULE.select_reconcile_candidates(
                [SERVICE], self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertNotIsInstance(caught.exception, MODULE.UnresolvedServicesError)
        self.assertIsNone(MODULE._METER)

    def test_budget_exhaustion_keeps_the_proven_half_and_names_the_rest(self):
        """An exhausted time budget is a per-service refusal, never a whole-batch one.

        2026-11-14: a 12-service scheduled reconcile ran out of RECONCILE_RESOLUTION_SECONDS
        while still searching older runs for some services, and the plain VerificationError
        refused the whole batch, including a service whose source was already proven.
        """
        slow = ["openbank-anacredit-service", "openbank-card-issuance-service"]
        newer = self.run_record(40, self.OLDER, "2026-10-17T12:00:00Z")
        older = self.run_record(39, self.OLDEST, "2026-10-16T12:00:00Z")
        clock = [0.0]

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [newer, older]})
            if path.endswith("/runs/40/attempts/1/jobs"):
                return FixtureResponse({"jobs": job_fixture()["jobs"][:3]})
            raise AssertionError(f"unexpected API request: {request.full_url}")

        def ancestor_then_expire(sha, _tip, *, deadline=None):
            del deadline
            if sha == self.OLDEST:
                clock[0] = 10.0**9  # the budget runs out while searching an older run
            return True

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE.time, "monotonic", lambda: clock[0]),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", ancestor_then_expire),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", return_value=True),
            self.assertRaises(MODULE.UnresolvedServicesError) as caught,
        ):
            MODULE.resolve_reconcile_service_sources(
                [SERVICE, *slow], self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(set(caught.exception.resolved), {SERVICE})
        self.assertEqual(caught.exception.missing, sorted(slow))
        self.assertIn("time budget", str(caught.exception))
        self.assertTrue(caught.exception.budget_exhausted)

    def test_budget_exhaustion_cli_reports_it_as_the_reason(self):
        """The CLI tells the gate WHY the remainder is unresolved, so it can say so per service."""
        err = MODULE.UnresolvedServicesError(
            "time budget",
            {SERVICE: {"sha": "a" * 40, "run_id": "1", "attempt": 1}},
            ["openbank-x-service"],
            budget_exhausted=True,
        )
        argv = ["v", "--resolve-reconcile-sources", json.dumps([SERVICE, "openbank-x-service"]), self.TIP]
        out = io.StringIO()
        with (
            patch.object(MODULE.sys, "argv", argv),
            patch.object(MODULE, "resolve_reconcile_service_sources", side_effect=err),
            patch.object(MODULE.sys, "stdout", out),
            patch.object(MODULE.sys, "stderr", io.StringIO()),
        ):
            self.assertEqual(MODULE.main(), 3)
        answer = json.loads(out.getvalue())
        self.assertEqual(answer["unresolved"], ["openbank-x-service"])
        self.assertIs(answer["budget_exhausted"], True)

    def test_read_failure_after_partial_progress_still_refuses_all(self):
        """Only the budget converts to a per-service refusal; a read failure does not.

        One service is fully proven from the newest run before the next run's jobs read
        answers 403. If the budget handler were widened to every VerificationError, this
        would come back as a partial answer and deploy the proven half on unread evidence.
        """
        newer = self.run_record(40, self.OLDER, "2026-10-17T12:00:00Z")
        older = self.run_record(39, self.OLDEST, "2026-10-16T12:00:00Z")
        other = "openbank-anacredit-service"
        proven = []

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [newer, older]})
            if path.endswith("/runs/40/attempts/1/jobs"):
                return FixtureResponse({"jobs": job_fixture()["jobs"][:3]})
            raise MODULE.HTTPError(
                request.full_url, 403, "Resource not accessible by integration", {}, None
            )

        def pact(service, sha, *, deadline=None):
            del deadline
            proven.append((service, sha))
            return True

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", pact),
            self.assertRaises(MODULE.VerificationError) as caught,
        ):
            MODULE.resolve_reconcile_service_sources(
                [SERVICE, other], self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(proven, [(SERVICE, self.OLDER)])  # partial progress really happened
        self.assertNotIsInstance(caught.exception, MODULE.UnresolvedServicesError)

    def test_api_failure_is_not_downgraded_to_a_per_service_refusal(self):
        def fake_urlopen(request, timeout):
            del request, timeout
            raise MODULE.HTTPError("u", 502, "bad gateway", {}, None)

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            self.assertRaises(MODULE.VerificationError) as caught,
        ):
            MODULE.resolve_reconcile_service_sources(
                [SERVICE], self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertNotIsInstance(caught.exception, MODULE.UnresolvedServicesError)

    def test_failed_verification_metadata_does_not_prove_the_service(self):
        run = self.run_record(36, self.OLDER, "2026-10-17T12:00:00Z")
        jobs = job_fixture()["jobs"] + [
            {"name": "verification-metadata (openbank-libs)", "conclusion": "failure"}
        ]
        with (
            patch.object(MODULE, "_json_pages", return_value=jobs),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
        ):
            proven = MODULE._jobs_prove_services(
                run, {SERVICE}, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(proven, set())

    def test_unexpanded_skipped_metadata_matrix_is_no_metadata_job(self):
        """The API shape of a main push that changed no build file (runs 43210743668,
        43331225900): one SKIPPED job named with the literal matrix template. Before
        this case existed every fixture omitted that job, so the resolver refused the
        commonest run shape while its tests stayed green."""
        run = self.run_record(38, self.OLDER, "2026-10-17T12:00:00Z")
        shard = "verification-metadata (${{ matrix.shard.label }})"
        module = "verification-metadata (${{ matrix.module }})"
        cases = (
            # (label, metadata jobs, expected metadata, service proven?)
            ("skipped shard template", [(shard, "skipped")], set(), True),
            ("skipped module template", [(module, "skipped")], set(), True),
            ("template but a shard was expected", [(shard, "skipped")],
             {"verification-metadata (shard 1/1)"}, False),
            ("template not skipped", [(shard, "failure")], set(), False),
            ("template cancelled", [(shard, "cancelled")], set(), False),
            ("template reported green", [(shard, "success")], set(), False),
            ("template beside a real shard",
             [(shard, "skipped"), ("verification-metadata (shard 1/1)", "success")],
             set(), False),
            ("two templates", [(shard, "skipped"), (module, "skipped")], set(), False),
            ("lookalike name", [("verification-metadata (${{ matrix.other }})", "skipped")],
             set(), False),
            ("unrecognized source contract", [(shard, "skipped")], None, False),
        )
        for label, metadata, expected, proves in cases:
            jobs = job_fixture()["jobs"] + [
                {"name": name, "conclusion": conclusion} for name, conclusion in metadata
            ]
            with (
                self.subTest(case=label),
                patch.object(MODULE, "_json_pages", return_value=jobs),
                patch.object(
                    MODULE, "_expected_verification_jobs", return_value=expected
                ),
            ):
                proven = MODULE._jobs_prove_services(
                    run, {SERVICE}, REPOSITORY, "fixture-token", "https://api.github.test"
                )
            self.assertEqual(proven, {SERVICE} if proves else set(), label)

    def test_unrelated_red_job_does_not_erase_a_green_service_with_skipped_matrix(self):
        """Two unrelated contract jobs killed by a runner shutdown reddened all-green;
        this service's own build and contract stayed green and remain valid evidence."""
        run = self.run_record(39, self.OLDER, "2026-10-17T12:00:00Z")
        other = "openbank-other-service"
        jobs = [
            job if job["name"] != "all-green" else job | {"conclusion": "failure"}
            for job in job_fixture()["jobs"]
        ] + [
            {"name": f"build ({other}) / {other} (build)", "conclusion": "success"},
            {"name": f"build ({other}) / {other} (contract)", "conclusion": "failure"},
            {
                "name": "verification-metadata (${{ matrix.shard.label }})",
                "conclusion": "skipped",
            },
        ]
        with (
            patch.object(MODULE, "_json_pages", return_value=jobs),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
        ):
            proven = MODULE._jobs_prove_services(
                run, {SERVICE, other}, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(proven, {SERVICE})

    def test_missing_required_verification_metadata_job_is_not_vacuously_green(self):
        run = self.run_record(35, self.OLDER, "2026-10-17T12:00:00Z")
        with (
            patch.object(MODULE, "_json_pages", return_value=job_fixture()["jobs"]),
            patch.object(
                MODULE,
                "_expected_verification_jobs",
                return_value={"openbank-libs-domain"},
            ),
        ):
            proven = MODULE._jobs_prove_services(
                run, {SERVICE}, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(proven, set())

    def test_push_metadata_matrix_uses_actual_shared_deriver_and_sharder(self):
        run = self.run_record(34, self.OLDER, "2026-10-17T12:00:00Z")
        inventory = [
            "openbank-ledger-service/build.gradle.kts",
            "openbank-libs-domain/build.gradle.kts",
        ]
        for paths in (
            inventory,
            ["gradle/verification-metadata.xml"],
            ["build-logic/src/main/plugin.kt"],
        ):

            def fake_git(args, paths=paths, **kwargs):
                del kwargs
                rows = inventory if args[1] == "ls-tree" else paths
                return subprocess.CompletedProcess(
                    args, 0, stdout="\n".join(rows) + "\n"
                )

            with (
                self.subTest(paths=paths),
                patch.object(
                    MODULE, "_source_metadata_contract", return_value=("shard", True)
                ),
                patch.object(MODULE.subprocess, "run", side_effect=fake_git),
            ):
                self.assertEqual(
                    MODULE._expected_verification_jobs(run),
                    {"verification-metadata (shard 1/1)"},
                )

    def test_actual_matrix_requires_all_successful_shards_for_exact_attempt(self):
        run = self.run_record(34, self.OLDER, "2026-10-17T12:00:00Z")
        expected = {f"verification-metadata (shard {i}/2)" for i in (1, 2)}
        metadata = [
            {"name": name, "conclusion": "success"} for name in sorted(expected)
        ]
        for state in ("success", "missing", "failure", "skipped", "duplicate", "extra"):
            jobs = job_fixture()["jobs"] + [dict(job) for job in metadata]
            if state == "missing":
                jobs.pop()
            elif state in {"failure", "skipped"}:
                jobs[-1]["conclusion"] = state
            elif state == "duplicate":
                jobs.append(dict(metadata[0]))
            elif state == "extra":
                jobs.append(
                    {
                        "name": "verification-metadata (unexpected)",
                        "conclusion": "success",
                    }
                )
            with (
                self.subTest(state=state),
                patch.object(
                    MODULE, "_expected_verification_jobs", return_value=expected
                ),
                patch.object(MODULE, "_json_pages", return_value=jobs) as api,
            ):
                proven = MODULE._jobs_prove_services(
                    run,
                    {SERVICE},
                    REPOSITORY,
                    "fixture-token",
                    "https://api.github.test",
                )
            self.assertEqual(proven, {SERVICE} if state == "success" else set())
            self.assertIn("/runs/34/attempts/1/jobs", api.call_args.args[0])

    def test_legacy_module_matrix_retains_its_original_shared_input_rules(self):
        run = self.run_record(34, self.OLDER, "2026-10-17T12:00:00Z")
        for changed, expected in (
            (f"{SERVICE}/build.gradle.kts\n", {f"verification-metadata ({SERVICE})"}),
            ("gradle/verification-metadata.xml\n", set()),
        ):
            with (
                self.subTest(changed=changed),
                patch.object(
                    MODULE, "_source_metadata_contract", return_value=("module", False)
                ),
                patch.object(
                    MODULE.subprocess,
                    "run",
                    return_value=subprocess.CompletedProcess([], 0, stdout=changed),
                ),
            ):
                self.assertEqual(MODULE._expected_verification_jobs(run), expected)

    def test_source_contract_ignores_unrelated_steps_but_rejects_changed_matrix(self):
        root = SCRIPT.parents[2]
        original = (root / ".github/workflows/services-ci.yml").read_text()
        for change, expected in (
            ("unchanged", ("shard", True)),
            ("unrelated-step", ("shard", True)),
            ("module", ("module", True)),
            ("unknown-matrix", None),
            ("wrong-output-binding", None),
            ("changed-deriver", None),
        ):
            workflow = original
            if change == "unrelated-step":
                workflow = workflow.replace(
                    "    steps:\n",
                    "    steps:\n      - name: unrelated diagnostic\n        run: echo diagnostic\n",
                    1,
                )
            elif change == "module":
                workflow = (
                    workflow.replace("matrix.shard.label", "matrix.module")
                    .replace(
                        "shard: ${{ fromJSON(needs.changes.outputs.verification-shards-json) }}",
                        "module: ${{ fromJSON(needs.changes.outputs.verification-modules-json) }}",
                    )
                    .replace("matrix.shard.modules", "matrix.module")
                )
            elif change == "wrong-output-binding":
                workflow = workflow.replace(
                    "${{ steps.detect.outputs.verification-shards-json }}",
                    "${{ steps.other.outputs.verification-shards-json }}",
                )
            elif change == "unknown-matrix":
                workflow = workflow.replace("matrix.shard.label", "matrix.unknown")

            def read_source(sha, path, deadline, workflow=workflow, change=change):
                self.assertEqual(sha, self.OLDER)
                del deadline
                if path.endswith("services-ci.yml"):
                    return workflow
                value = (root / path).read_text()
                return (
                    value + "\nUNKNOWN = True\n"
                    if change == "changed-deriver"
                    and path.endswith("derive-verification-modules.py")
                    else value
                )

            with (
                self.subTest(change=change),
                patch.object(MODULE, "_git_source", side_effect=read_source),
            ):
                self.assertEqual(
                    MODULE._source_metadata_contract(self.OLDER, None), expected
                )

    def test_unknown_source_contract_cannot_prove_metadata(self):
        run = self.run_record(34, self.OLDER, "2026-10-17T12:00:00Z")
        with patch.object(MODULE, "_source_metadata_contract", return_value=None):
            self.assertIsNone(MODULE._expected_verification_jobs(run))

    def test_paginates_and_chooses_newest_service_success_even_if_unrelated_job_failed(
        self,
    ):
        runs_url = f"https://api.github.test/repos/{REPOSITORY}/actions/workflows/services-ci.yml/runs"
        first_page = {
            "workflow_runs": [
                self.run_record(
                    30, "c" * 40, "2026-10-17T12:00:00Z", conclusion="failure"
                ),
                self.run_record(29, "d" * 40, "2026-10-17T11:00:00Z"),
            ]
        }
        second_page = {
            "workflow_runs": [
                self.run_record(28, self.OLDER, "2026-10-17T10:00:00Z"),
                self.run_record(
                    27, self.OLDEST, "2026-10-17T09:00:00Z", conclusion="failure"
                ),
            ]
        }
        requested: list[str] = []

        def fake_urlopen(request, timeout):
            del timeout
            url = request.full_url
            requested.append(url)
            parsed = urlsplit(url)
            query = parse_qs(parsed.query)
            page = query.get("page", ["1"])[0]
            if parsed.path.endswith("/services-ci.yml/runs"):
                if page == "1":
                    return FixtureResponse(
                        first_page,
                        {
                            "Link": f'<{runs_url}?branch=main&per_page=100&page=2>; rel="next"'
                        },
                    )
                if page == "2":
                    return FixtureResponse(second_page)
            if parsed.path.endswith("/runs/30/attempts/1/jobs"):
                return FixtureResponse(job_fixture())
            if parsed.path.endswith("/runs/29/attempts/1/jobs"):
                return FixtureResponse(
                    {"jobs": [{"name": "unrelated", "conclusion": "success"}]}
                )
            if parsed.path.endswith("/runs/28/attempts/1/jobs"):
                return FixtureResponse(job_fixture())
            if parsed.path.endswith("/runs/27/attempts/1/jobs"):
                return FixtureResponse(job_fixture())
            raise AssertionError(f"unexpected API request: {url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(
                MODULE,
                "_is_ancestor",
                side_effect=lambda source, _tip, **_kwargs: source != "d" * 40,
            ) as ancestor,
            patch.object(MODULE, "_tree_equivalent", return_value=True) as equivalent,
            patch.object(
                MODULE,
                "_exact_pact_exists",
                side_effect=lambda _service, sha, **_kwargs: sha == self.OLDEST,
            ) as pact,
        ):
            result = MODULE.resolve_reconcile_service_source(
                SERVICE,
                self.TIP,
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )

        self.assertEqual(result, (self.OLDEST, "27", 1))
        self.assertTrue(any("page=2" in url for url in requested))
        self.assertTrue(
            any(args.args == ("d" * 40, self.TIP) for args in ancestor.call_args_list)
        )
        self.assertEqual(
            equivalent.call_args_list[-1].args, (SERVICE, self.OLDEST, self.TIP)
        )
        self.assertEqual(
            [entry.args[:2] for entry in pact.call_args_list],
            [(SERVICE, "c" * 40), (SERVICE, self.OLDER), (SERVICE, self.OLDEST)],
        )

    def test_rejects_non_main_and_invalid_runs_without_considering_their_jobs(self):
        body = {
            "workflow_runs": [
                self.run_record(
                    31, "c" * 40, "2026-10-17T12:00:00Z", head_branch="feature"
                ),
                self.run_record(
                    32, self.OLDER, "2026-10-17T11:00:00Z", event="schedule"
                ),
            ]
        }

        def fake_urlopen(request, timeout):
            del timeout
            if urlsplit(request.full_url).path.endswith("/services-ci.yml/runs"):
                return FixtureResponse(body)
            raise AssertionError("ineligible run must not fetch jobs")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            self.assertRaises(MODULE.VerificationError),
        ):
            MODULE.resolve_reconcile_service_source(
                SERVICE,
                self.TIP,
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )

    def test_changed_tree_and_missing_exact_pact_are_not_reused(self):
        run = self.run_record(33, self.OLDER, "2026-10-17T12:00:00Z")

        def fake_urlopen(request, timeout):
            del timeout
            if urlsplit(request.full_url).path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            if urlsplit(request.full_url).path.endswith("/runs/33/attempts/1/jobs"):
                return FixtureResponse(job_fixture())
            raise AssertionError(f"unexpected API request: {request.full_url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=False),
            patch.object(MODULE, "_exact_pact_exists", return_value=False) as pact,
            self.assertRaises(MODULE.VerificationError),
        ):
            MODULE.resolve_reconcile_service_source(
                SERVICE,
                self.TIP,
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )
        pact.assert_not_called()

    def test_equivalent_source_without_exact_pact_is_not_reused(self):
        run = self.run_record(35, self.OLDER, "2026-10-17T12:00:00Z")

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            if path.endswith("/runs/35/attempts/1/jobs"):
                return FixtureResponse(job_fixture())
            raise AssertionError(f"unexpected API request: {request.full_url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", return_value=False),
            self.assertRaises(MODULE.VerificationError),
        ):
            MODULE.resolve_reconcile_service_source(
                SERVICE,
                self.TIP,
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )

    def test_failed_service_child_and_api_failure_are_not_evidence(self):
        run = self.run_record(34, self.OLDER, "2026-10-17T12:00:00Z")
        failed = job_fixture()
        contract = next(job for job in failed["jobs"] if "(contract)" in job["name"])
        contract["conclusion"] = "failure"

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            if path.endswith("/runs/34/attempts/1/jobs"):
                return FixtureResponse(failed)
            raise AssertionError(f"unexpected API request: {request.full_url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists") as pact,
            self.assertRaises(MODULE.VerificationError),
        ):
            MODULE.resolve_reconcile_service_source(
                SERVICE,
                self.TIP,
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )
        pact.assert_not_called()

    def test_skips_latest_run_without_service_jobs_and_uses_older_successful_run(self):
        latest = self.run_record(36, self.OLDER, "2026-10-17T12:00:00Z")
        previous = self.run_record(35, self.OLDER, "2026-10-17T11:00:00Z")

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [latest, previous]})
            if path.endswith("/runs/36/attempts/1/jobs"):
                return FixtureResponse(
                    {"jobs": [{"name": "other service", "conclusion": "success"}]}
                )
            if path.endswith("/runs/35/attempts/1/jobs"):
                return FixtureResponse(job_fixture())
            raise AssertionError(f"unexpected API request: {request.full_url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", return_value=True),
        ):
            result = MODULE.resolve_reconcile_service_source(
                SERVICE,
                self.TIP,
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )
        self.assertEqual(result, (self.OLDER, "35", 1))

    def test_global_build_inputs_differ_is_proven_only_from_two_readable_trees(self):
        import os
        import tempfile

        def git(*args, cwd):
            return subprocess.run(
                ["git", "-c", "commit.gpgsign=false", "-c", "user.email=t@example.com",
                 "-c", "user.name=t", *args],
                cwd=cwd, check=True, capture_output=True, text=True,
            ).stdout.strip()

        # run-gates supplies a private GIT_INDEX_FILE for the checkout. The fixture
        # must neither stage into that index nor read its objects through the comparator.
        fixture_env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
        fixture_env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, fixture_env, clear=True):
            git("init", "-q", ".", cwd=tmp)
            runtime_dir = "openbank-infra/docker/golden-runtime"
            dirs = MODULE._global_input_dirs()
            self.assertTrue({"build-logic", "gradle", "config", runtime_dir}.issubset(dirs))
            # Seed all shared directories from the comparator's declared scope.
            # Begin before the golden runtime existed to exercise historical commits.
            for d in dirs:
                if d == runtime_dir:
                    continue
                Path(tmp, d).mkdir(parents=True, exist_ok=True)
                Path(tmp, d, "f").write_text("1\n")
                git("add", "--", f"{d}/f", cwd=tmp)
            git("commit", "-qm", "before runtime", cwd=tmp)
            before_runtime = git("rev-parse", "HEAD", cwd=tmp)
            Path(tmp, runtime_dir).mkdir(parents=True, exist_ok=True)
            Path(tmp, runtime_dir, "HealthProbe.java").write_text("1\n")
            git("add", "--", f"{runtime_dir}/HealthProbe.java", cwd=tmp)
            git("commit", "-qm", "base", cwd=tmp)
            base = git("rev-parse", "HEAD", cwd=tmp)
            Path(tmp, "README.md").write_text("x\n")
            git("add", "--", "README.md", cwd=tmp)
            git("commit", "-qm", "docs", cwd=tmp)
            same = git("rev-parse", "HEAD", cwd=tmp)
            Path(tmp, "build-logic", "f").write_text("2\n")
            git("add", "--", "build-logic/f", cwd=tmp)
            git("commit", "-qm", "build-logic", cwd=tmp)
            changed = git("rev-parse", "HEAD", cwd=tmp)
            Path(tmp, runtime_dir, "HealthProbe.java").write_text("2\n")
            git("add", "--", f"{runtime_dir}/HealthProbe.java", cwd=tmp)
            git("commit", "-qm", "runtime probe", cwd=tmp)
            runtime_changed = git("rev-parse", "HEAD", cwd=tmp)
            self.assertEqual(git("diff", "--name-only", changed, runtime_changed, cwd=tmp),
                             f"{runtime_dir}/HealthProbe.java")
            cwd = os.getcwd()
            os.chdir(tmp)
            try:
                self.assertTrue(MODULE._global_build_inputs_differ(base, changed))
                self.assertTrue(MODULE._global_build_inputs_differ(changed, runtime_changed))
                self.assertFalse(MODULE._global_build_inputs_differ(base, same))
                # A directory that did not exist yet IS a difference: the comparator refuses
                # ABSENT against present, so the prefilter may say so without running it.
                self.assertTrue(MODULE._global_build_inputs_differ(before_runtime, base))
                # Unreadable evidence is never "differs": fall back to the full proof.
                self.assertFalse(MODULE._global_build_inputs_differ("f" * 40, changed))
            finally:
                os.chdir(cwd)

    def test_resolver_skips_per_service_proofs_when_global_build_inputs_differ(self):
        runs = {
            "workflow_runs": [
                self.run_record(30, "c" * 40, "2026-10-17T12:00:00Z"),
            ]
        }

        def fake_urlopen(request, timeout):
            del timeout
            if urlsplit(request.full_url).path.endswith("/services-ci.yml/runs"):
                return FixtureResponse(runs)
            raise AssertionError(f"unexpected API request: {request.full_url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_global_build_inputs_differ", return_value=True),
            patch.object(MODULE, "_is_gradle_module", return_value=True),
            patch.object(MODULE, "_push_might_build_service") as might_build,
            patch.object(MODULE, "_tree_equivalent", return_value=True) as equivalent,
            self.assertRaises(MODULE.VerificationError),
        ):
            MODULE.resolve_reconcile_service_source(
                SERVICE, self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(might_build.call_count, 0)
        self.assertEqual(equivalent.call_count, 0)

    def test_self_built_service_is_not_skipped_by_gradle_global_inputs(self):
        runs = {"workflow_runs": [self.run_record(30, "c" * 40, "2026-10-17T12:00:00Z")]}

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse(runs)
            if path.endswith("/runs/30/attempts/1/jobs"):
                return FixtureResponse(job_fixture())
            raise AssertionError(f"unexpected API request: {request.full_url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_global_build_inputs_differ", return_value=True),
            patch.object(MODULE, "_is_gradle_module", return_value=False),
            patch.object(MODULE, "_push_might_build_service", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True) as equivalent,
            patch.object(MODULE, "_exact_pact_exists", return_value=True),
        ):
            result = MODULE.resolve_reconcile_service_source(
                SERVICE, self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(result[0], "c" * 40)
        self.assertGreaterEqual(equivalent.call_count, 1)


    def _git_fixture(self, tmp):
        """Real commits: base, a docs-only child, then a change inside the service."""

        def git(*args):
            return subprocess.run(
                ["git", "-c", "commit.gpgsign=false", "-c", "user.email=t@example.com",
                 "-c", "user.name=t", *args],
                cwd=tmp, check=True, capture_output=True, text=True,
            ).stdout.strip()

        def commit(path, text):
            target = Path(tmp, path)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text)
            git("add", "--", path)
            git("commit", "-qm", path)
            return git("rev-parse", "HEAD")

        git("init", "-q", ".")
        commit(
            ".github/workflows/auto-deploy.yml",
            "env:\n  ANALYTICS_SINK_TYPE: x\n  AGENT_SVID_NONCE_STORE: y\n",
        )
        commit(f"{SERVICE}/build.gradle.kts", "x\n")
        base = commit(f"{SERVICE}/src/main/A.kt", "1\n")
        docs = commit("docs/a.md", "x\n")
        changed = commit(f"{SERVICE}/src/main/A.kt", "2\n")
        return base, docs, changed

    def _in_git_fixture(self):
        import contextlib
        import os
        import tempfile

        @contextlib.contextmanager
        def fixture():
            env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
            env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
            with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, env, clear=True):
                shas = self._git_fixture(tmp)
                cwd = os.getcwd()
                os.chdir(tmp)
                try:
                    yield shas
                finally:
                    os.chdir(cwd)

        return fixture()

    def test_tree_prefilter_only_rejects_what_the_comparator_rejects(self):
        comparator = str(SCRIPT.with_name("pact-version-tree-equivalent.sh"))

        def proof(source, tip):
            return subprocess.run(
                ["bash", comparator, SERVICE, source, tip], capture_output=True, check=False
            ).returncode

        with self._in_git_fixture() as (base, docs, changed):
            # Positive control: an equivalent tree is neither pruned nor refused.
            self.assertFalse(MODULE._own_tree_differs(SERVICE, base, docs))
            self.assertEqual(proof(base, docs), 0)
            self.assertTrue(MODULE._own_tree_differs(SERVICE, docs, changed))
            self.assertEqual(proof(docs, changed), 1)
            # An unreadable commit is never "differs": the full proof decides.
            self.assertFalse(MODULE._own_tree_differs(SERVICE, "f" * 40, changed))

    def test_non_equivalent_source_is_refused_without_comparator_or_jobs_calls(self):
        with self._in_git_fixture() as (_base, docs, changed):
            run = self.run_record(30, docs, "2026-10-17T12:00:00Z")

            def fake_urlopen(request, timeout):
                del timeout
                if urlsplit(request.full_url).path.endswith("/services-ci.yml/runs"):
                    return FixtureResponse({"workflow_runs": [run]})
                raise AssertionError(f"unexpected API request: {request.full_url}")

            with (
                patch.object(MODULE, "urlopen", fake_urlopen),
                patch.object(MODULE, "_tree_equivalent") as equivalent,
                self.assertRaises(MODULE.UnresolvedServicesError) as caught,
            ):
                MODULE.resolve_reconcile_service_sources(
                    [SERVICE], changed, REPOSITORY, "fixture-token", "https://api.github.test"
                )
        self.assertEqual(equivalent.call_count, 0)
        self.assertEqual(caught.exception.missing, [SERVICE])
        self.assertFalse(caught.exception.budget_exhausted)

    def test_stuck_service_does_not_starve_its_peers(self):
        """One member whose own proofs eat the budget is set aside; the rest still resolve."""
        stuck = "openbank-anacredit-service"
        newer = self.run_record(40, self.OLDER, "2026-10-17T12:00:00Z", event="workflow_dispatch")
        older = self.run_record(39, self.OLDEST, "2026-10-16T12:00:00Z", event="workflow_dispatch")
        clock = [0.0]
        stuck_calls = []

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [newer, older]})
            if path.endswith("/runs/40/attempts/1/jobs"):
                return FixtureResponse({"jobs": job_fixture(stuck)["jobs"][:3]})
            if path.endswith("/runs/39/attempts/1/jobs"):
                both = job_fixture()["jobs"][:3] + job_fixture(stuck)["jobs"][1:3]
                return FixtureResponse({"jobs": both})
            raise AssertionError(f"unexpected API request: {request.full_url}")

        def equivalent(service, source, _tip, *, deadline=None):
            del deadline
            if service == stuck:
                stuck_calls.append(source)
                clock[0] += MODULE.RECONCILE_RESOLUTION_SECONDS * 0.7
                return False
            return True

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "CANDIDATE_WORKERS", 1),
            patch.object(MODULE.time, "monotonic", lambda: clock[0]),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", equivalent),
            patch.object(MODULE, "_exact_pact_exists", return_value=True),
            self.assertRaises(MODULE.UnresolvedServicesError) as caught,
        ):
            MODULE.resolve_reconcile_service_sources(
                [SERVICE, stuck], self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(stuck_calls, [self.OLDER])
        self.assertEqual(set(caught.exception.resolved), {SERVICE})
        self.assertEqual(caught.exception.missing, [stuck])
        self.assertTrue(caught.exception.budget_exhausted)

    def test_uniformly_slow_batch_sets_nobody_aside(self):
        names = [SERVICE, "openbank-anacredit-service", "openbank-card-issuance-service"]
        spent = dict.fromkeys(names, 100.0)
        self.assertFalse(any(MODULE._is_starving(n, names, spent, 35.0) for n in names))
        spent[SERVICE] = 400.0
        self.assertTrue(MODULE._is_starving(SERVICE, names, spent, 35.0))
        # A single member has no peers to starve: it keeps the whole budget.
        self.assertFalse(MODULE._is_starving(SERVICE, [SERVICE], spent, 35.0))

    def test_push_selection_filter_keeps_every_input_that_can_build_a_service(self):
        modules = frozenset({SERVICE, "openbank-other-service"})
        for path in (
            f"{SERVICE}/src/main/A.kt",
            "openbank-libs-runtime/src/main/B.kt",
            "build-logic/x.kts",
            ".github/workflows/services-ci.yml",
            "pacts/a.json",
            "settings.gradle.kts",
            "ci/artifacts.lock",  # unattributable: Services CI builds the whole fleet
        ):
            self.assertTrue(MODULE._push_could_select(SERVICE, [path], modules), path)
        self.assertTrue(MODULE._push_could_select(SERVICE, None))  # unreadable diff
        self.assertFalse(
            MODULE._push_could_select(
                SERVICE, ["openbank-other-service/src/A.kt", "docs/a.md"], modules
            )
        )

    def _resolve_two_runs(self, *, budget=400, reserve=150, headers=None):
        """SERVICE is proven by the newer run; the peer only by the older one."""
        peer = "openbank-anacredit-service"
        newer = self.run_record(40, self.OLDER, "2026-10-17T12:00:00Z", event="workflow_dispatch")
        older = self.run_record(39, self.OLDEST, "2026-10-16T12:00:00Z", event="workflow_dispatch")

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [newer, older]}, headers)
            if path.endswith("/runs/40/attempts/1/jobs"):
                return FixtureResponse({"jobs": job_fixture()["jobs"][:3]}, headers)
            return FixtureResponse({"jobs": job_fixture(peer)["jobs"][:3]}, headers)

        errors = io.StringIO()
        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "RECONCILE_REQUEST_BUDGET", budget),
            patch.object(MODULE, "RECONCILE_QUOTA_RESERVE", reserve),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", return_value=True),
            patch.object(MODULE.sys, "stderr", errors),
        ):
            try:
                result, error = MODULE.resolve_reconcile_service_sources(
                    [SERVICE, peer], self.TIP, REPOSITORY, "fixture-token",
                    "https://api.github.test",
                ), None
            except MODULE.UnresolvedServicesError as caught:
                result, error = caught.resolved, caught
        return result, error, errors.getvalue()

    def test_requests_are_reported_per_service(self):
        result, error, report = self._resolve_two_runs()
        self.assertIsNone(error)
        self.assertEqual(len(result), 2)
        self.assertIn("used 3 API request(s)", report)
        self.assertIn(f"{SERVICE}: 0.5 request(s) as its share of 1 jobs read(s)", report)
        self.assertIn("anacredit-service: 1.5 request(s) as its share of 2 jobs read(s)", report)
        self.assertIsNone(MODULE._METER)

    def test_request_budget_stops_cleanly_and_keeps_the_proven_half(self):
        result, error, report = self._resolve_two_runs(budget=2)
        self.assertEqual(set(result), {SERVICE})
        self.assertEqual(error.missing, ["openbank-anacredit-service"])
        self.assertIn("API request budget (used 2 of 2", str(error))
        self.assertIn("used 2 API request(s)", report)

    def test_quota_reserve_stops_before_the_token_runs_out(self):
        result, error, _ = self._resolve_two_runs(headers={"X-RateLimit-Remaining": "150"})
        self.assertEqual(result, {})
        self.assertIn("token quota remaining 150, reserve 150", str(error))

    def test_a_shared_input_change_costs_no_per_service_tree_call(self):
        run = self.run_record(30, self.OLDER, "2026-10-17T12:00:00Z")

        def fake_urlopen(request, timeout):
            del timeout
            if urlsplit(request.full_url).path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            raise AssertionError(f"unexpected API request: {request.full_url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_global_build_inputs_differ", return_value=True),
            patch.object(MODULE, "_is_gradle_module", return_value=True),
            patch.object(MODULE, "_own_tree_differs") as own_tree,
            self.assertRaises(MODULE.UnresolvedServicesError),
        ):
            MODULE.resolve_reconcile_service_sources(
                [SERVICE], self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(own_tree.call_count, 0)

    def test_set_aside_member_does_not_mark_searched_members_not_reached(self):
        """Pact probe time counts toward the share; a peer that was searched stays "searched"."""
        stuck = "openbank-anacredit-service"
        run = self.run_record(40, self.OLDER, "2026-10-17T12:00:00Z", event="workflow_dispatch")
        clock = [0.0]

        def fake_urlopen(request, timeout):
            del timeout
            if urlsplit(request.full_url).path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            return FixtureResponse({"jobs": job_fixture(stuck)["jobs"][:3]})

        def slow_probe(_service, _sha, *, deadline=None):
            del deadline
            clock[0] += MODULE.RECONCILE_RESOLUTION_SECONDS * 0.7
            return False

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE.time, "monotonic", lambda: clock[0]),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", slow_probe),
            patch.object(MODULE, "_names_no_committed_pact", return_value=False),
            patch.object(MODULE.sys, "stderr", io.StringIO()),
            self.assertRaises(MODULE.UnresolvedServicesError) as caught,
        ):
            MODULE.resolve_reconcile_service_sources(
                [SERVICE, stuck], self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(caught.exception.missing, sorted([SERVICE, stuck]))
        self.assertIn(f"fair share of the time budget used up: {stuck}", str(caught.exception))
        self.assertFalse(caught.exception.budget_exhausted)

    def test_equivalent_source_without_job_evidence_is_refused(self):
        run = self.run_record(30, self.OLDER, "2026-10-17T12:00:00Z", event="workflow_dispatch")

        def fake_urlopen(request, timeout):
            del timeout
            if urlsplit(request.full_url).path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            return FixtureResponse({"jobs": job_fixture()["jobs"][:2]})

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", return_value=True),
            self.assertRaises(MODULE.UnresolvedServicesError) as caught,
        ):
            MODULE.resolve_reconcile_service_sources(
                [SERVICE], self.TIP, REPOSITORY, "fixture-token", "https://api.github.test"
            )
        self.assertEqual(caught.exception.resolved, {})

    def test_resolver_api_failure_is_a_refusal(self):
        def fail_urlopen(_request, timeout):
            del timeout
            raise URLError("unavailable")

        with (
            patch.object(MODULE, "urlopen", fail_urlopen),
            self.assertRaises(MODULE.VerificationError),
        ):
            MODULE.resolve_reconcile_service_source(
                SERVICE,
                self.TIP,
                REPOSITORY,
                "fixture-token",
                "https://api.github.test",
            )


class ReconcileQuotaAndContractFreeTest(unittest.TestCase):
    """2026-11-15: a quota 403 read as "no source"; a contract-free service never resolved."""

    TIP = "f" * 40
    OLDER = "a" * 40

    def quota_error(self, code: int, headers: dict) -> HTTPError:
        return HTTPError("https://api.github.test/jobs", code, "reason", headers, None)

    def test_quota_exhaustion_is_transient_not_a_refusal_of_evidence(self):
        for code, headers in (
            (403, {"X-RateLimit-Remaining": "0", "X-RateLimit-Reset": "1794727141"}),
            (429, {"Retry-After": "60"}),
            (403, {"Retry-After": "30"}),
        ):
            with self.subTest(code=code, headers=headers):
                with patch.object(
                    MODULE, "urlopen", side_effect=self.quota_error(code, headers)
                ):
                    with self.assertRaises(MODULE.TransientApiError) as caught:
                        MODULE._json_pages("https://api.github.test/jobs", "fixture-token")
                self.assertIn("retry later", str(caught.exception))

    def test_permission_denial_stays_an_ordinary_refusal(self):
        for headers in ({}, {"X-RateLimit-Remaining": "4999"}):
            with self.subTest(headers=headers):
                with patch.object(
                    MODULE, "urlopen", side_effect=self.quota_error(403, headers)
                ):
                    with self.assertRaises(MODULE.VerificationError) as caught:
                        MODULE._json_pages("https://api.github.test/jobs", "fixture-token")
                self.assertNotIsInstance(caught.exception, MODULE.TransientApiError)

    def test_cli_reports_quota_as_exit_4_for_both_resolver_entry_points(self):
        transient = MODULE.TransientApiError("GitHub Actions API /jobs failed (HTTP 403)")
        for argv, target in (
            (["x", "--resolve-reconcile-sources", json.dumps([SERVICE]), self.TIP],
             "resolve_reconcile_service_sources"),
            (["x", "--verify-services", json.dumps({SERVICE: self.TIP})],
             "verify_successful_services_ci"),
        ):
            with self.subTest(entry=argv[1]):
                with (
                    patch.object(MODULE.sys, "argv", argv),
                    patch.object(MODULE, target, side_effect=transient),
                    patch("sys.stderr", new_callable=io.StringIO) as stderr,
                ):
                    self.assertEqual(MODULE.main(), 4)
                self.assertIn("not evaluated", stderr.getvalue())
                self.assertNotIn("::error::", stderr.getvalue())

    def test_a_pact_added_after_the_source_at_tip_refuses(self):
        refused, names = self.resolve_with(names_no_pact=lambda svc, sha, deadline=None: sha != self.TIP)
        self.assertIsInstance(refused, MODULE.UnresolvedServicesError)
        self.assertIn(self.TIP, [call.args[1] for call in names.call_args_list])

    def resolve_with(self, *, names_no_pact):
        run = {
            "id": 41, "run_attempt": 1, "head_sha": self.OLDER, "head_branch": "main",
            "event": "push", "status": "completed", "conclusion": "failure",
            "created_at": "2026-11-14T15:42:36Z",
        }

        def fake_urlopen(request, timeout):
            del timeout
            path = urlsplit(request.full_url).path
            if path.endswith("/services-ci.yml/runs"):
                return FixtureResponse({"workflow_runs": [run]})
            if path.endswith("/runs/41/attempts/1/jobs"):
                return FixtureResponse(job_fixture())
            raise AssertionError(f"unexpected API request: {request.full_url}")

        with (
            patch.object(MODULE, "urlopen", fake_urlopen),
            patch.object(MODULE, "_expected_verification_jobs", return_value=set()),
            patch.object(MODULE, "_is_ancestor", return_value=True),
            patch.object(MODULE, "_push_might_build_service", return_value=True),
            patch.object(MODULE, "_global_build_inputs_differ", return_value=False),
            patch.object(MODULE, "_tree_equivalent", return_value=True),
            patch.object(MODULE, "_exact_pact_exists", return_value=False),
            patch.object(
                MODULE, "_names_no_committed_pact",
                **({"side_effect": names_no_pact} if callable(names_no_pact)
                   else {"return_value": names_no_pact}),
            ) as names,
        ):
            try:
                return MODULE.resolve_reconcile_service_sources(
                    [SERVICE], self.TIP, REPOSITORY, "fixture-token",
                    "https://api.github.test",
                ), names
            except MODULE.UnresolvedServicesError as exc:
                return exc, names

    def test_contract_free_service_resolves_without_a_pact_version(self):
        resolved, names = self.resolve_with(names_no_pact=True)
        self.assertEqual(
            resolved,
            {SERVICE: {"sha": self.OLDER, "run_id": "41", "attempt": 1, "contract_free": True}},
        )
        self.assertEqual(
            sorted(call.args[1] for call in names.call_args_list), sorted([self.OLDER, self.TIP])
        )

    def test_a_service_named_by_a_committed_pact_still_needs_its_exact_version(self):
        refused, _ = self.resolve_with(names_no_pact=False)
        self.assertIsInstance(refused, MODULE.UnresolvedServicesError)
        self.assertEqual(refused.missing, [SERVICE])
        self.assertEqual(refused.resolved, {})

    def test_committed_pact_lookup_reads_the_real_tree_and_fails_closed(self):
        head = subprocess.run(
            ["git", "rev-parse", "HEAD"], check=True, capture_output=True, text=True,
            cwd=SCRIPT.parent,
        ).stdout.strip()
        # Measured on this tree: ap2 is named by no pact; pid is the provider of delegation's.
        self.assertTrue(MODULE._names_no_committed_pact("openbank-ap2-service", head))
        self.assertFalse(MODULE._names_no_committed_pact("openbank-pid-service", head))
        self.assertFalse(MODULE._names_no_committed_pact("openbank-delegation-service", head))
        self.assertFalse(MODULE._names_no_committed_pact("openbank-anacredit-service", "0" * 40))

    def test_names_no_committed_pact_entry_point_needs_every_sha_free(self):
        # Entry point of the completed-CI handoff (#19387): exit 0 only when EVERY sha is free.
        head = subprocess.run(
            ["git", "rev-parse", "HEAD"], check=True, capture_output=True, text=True,
            cwd=SCRIPT.parent,
        ).stdout.strip()
        for service, shas, expected in (
            ("openbank-ap2-service", [head, head], 0),
            ("openbank-pid-service", [head], 1),
            ("openbank-ap2-service", [head, "0" * 40], 1),
            ("not-a-service", [head], 2),
            ("openbank-ap2-service", ["short"], 2),
        ):
            with self.subTest(service=service, shas=shas), patch.object(
                MODULE.sys, "argv", ["x", "--names-no-committed-pact", service, *shas]
            ):
                self.assertEqual(MODULE.main(), expected)


if __name__ == "__main__":
    unittest.main(verbosity=2)
