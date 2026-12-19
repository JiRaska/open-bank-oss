# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Deterministic tests for the ADR-0356 schedule consumer and bounded dispatch core."""

from __future__ import annotations

import io
import json
import pathlib
import queue
import sys
import tempfile
import threading
import unittest
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.request import Request, urlopen

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "perf/scripts"))

from adr_0356_fixture_handoff import FixtureManifest, RunFixtureStore
from adr_0356_open_loop import (
    Arrival,
    Bucket,
    RunConfig,
    Schedule,
    load_adr0356_schedule,
    prepare_fixture_arrival,
    start_fixture_open_loop,
    start_open_loop,
)
from adr_0356_soak_schedule import (
    load_profile,
    validate_peak_starts,
    write_schedule,
)


class StepClock:
    def __init__(self, start_ns: int = 0):
        self._now = start_ns
        self._lock = threading.Lock()
        self.requested: queue.Queue[int] = queue.Queue()
        self.steps: queue.Queue[int] = queue.Queue()

    def now_ns(self) -> int:
        with self._lock:
            return self._now

    def wait_until_ns(self, deadline_ns: int, cancelled: threading.Event) -> bool:
        self.requested.put(deadline_ns)
        while not cancelled.is_set():
            try:
                value = self.steps.get(timeout=0.01)
            except queue.Empty:
                continue
            with self._lock:
                self._now = value
            return True
        return False

    def advance_next(self, now_ns: int, timeout: float = 1.0) -> int:
        deadline = self.requested.get(timeout=timeout)
        self.steps.put(now_ns)
        return deadline


class OpenLoopScheduleTest(unittest.TestCase):
    def test_arrival_indexes_and_offsets_are_exact(self) -> None:
        schedule = Schedule(1, 4, (Bucket(0, 4),))
        schedule.validate()

        events = list(schedule.arrivals_from(10_000))

        self.assertEqual([event.index for event in events], [0, 1, 2, 3])
        self.assertEqual([event.within_bucket_index for event in events], [0, 1, 2, 3])
        self.assertEqual([event.due_offset_ns for event in events], [0, 250_000_000, 500_000_000, 750_000_000])
        self.assertEqual([event.due_ns for event in events], [10_000, 250_010_000, 500_010_000, 750_010_000])

    def test_schedule_loader_accepts_only_profile_bound_complete_jsonl(self) -> None:
        profile, profile_sha256 = load_profile(ROOT)
        starts = validate_peak_starts(profile, [2_400, 30_000, 60_000])
        with tempfile.TemporaryFile(mode="w+", encoding="utf-8", newline="") as artifact:
            write_schedule(profile, starts, profile_sha256, artifact)
            artifact.seek(0)
            schedule = load_adr0356_schedule(artifact, ROOT)

        self.assertEqual(schedule.duration_seconds, 259_200)
        self.assertEqual(schedule.expected_arrivals, 30_000_000)
        self.assertEqual(schedule.buckets[0], Bucket(0, 44))
        self.assertEqual(schedule.buckets[-1].elapsed_second, 259_199)

    def test_schedule_loader_rejects_tampered_bucket(self) -> None:
        profile, profile_sha256 = load_profile(ROOT)
        starts = validate_peak_starts(profile, [2_400, 30_000, 60_000])
        with tempfile.TemporaryFile(mode="w+", encoding="utf-8", newline="") as artifact:
            write_schedule(profile, starts, profile_sha256, artifact)
            artifact.seek(0)
            records = artifact.readlines()
        bucket = json.loads(records[1])
        bucket["instruction_arrivals"] += 1
        records[1] = json.dumps(bucket) + "\n"
        with self.assertRaisesRegex(ValueError, "exact arrival schedule"):
            load_adr0356_schedule(io.StringIO("".join(records)), ROOT)

    def test_bounded_backpressure_drops_late_work_instead_of_catchup_burst(self) -> None:
        first_request = threading.Event()
        release_first_request = threading.Event()
        received_indexes: list[int] = []
        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                received_indexes.append(body["index"])
                if body["index"] == 0:
                    first_request.set()
                    release_first_request.wait(timeout=2)
                self.send_response(204)
                self.end_headers()

            def log_message(self, _format, *_args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server.daemon_threads = True
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        clock = StepClock()

        def dispatch(event: Arrival) -> None:
            request = Request(
                f"http://127.0.0.1:{server.server_port}/local-fixture",
                data=json.dumps({"index": event.index}).encode(),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urlopen(request, timeout=2) as response:
                if response.status != 204:
                    raise AssertionError(f"unexpected loopback status {response.status}")

        handle = start_open_loop(
            Schedule(1, 4, (Bucket(0, 4),)),
            dispatch,
            RunConfig(workers=1, queue_capacity=1, max_dispatch_lag_ns=100_000_000),
            clock,
        )
        try:
            first_deadline = clock.advance_next(0)
            self.assertEqual(first_deadline, 0)
            self.assertTrue(first_request.wait(timeout=2))

            for expected_due in (250_000_000, 500_000_000, 750_000_000):
                self.assertEqual(clock.advance_next(expected_due), expected_due)

            self.assertTrue(
                handle.wait_for_stats(
                    lambda stats: stats.intended == 4 and stats.queue_full_dropped == 2,
                    timeout=2,
                )
            )
        finally:
            release_first_request.set()
            server.shutdown()
            server.server_close()
            server_thread.join(timeout=2)

        self.assertTrue(handle.wait(timeout=2))
        stats = handle.snapshot()
        self.assertEqual(received_indexes, [0])
        self.assertEqual(stats.intended, 4)
        self.assertEqual(stats.enqueued, 2)
        self.assertEqual(stats.dispatch_started, 1)
        self.assertEqual(stats.completed, 1)
        self.assertEqual(stats.queue_full_dropped, 2)
        self.assertEqual(stats.stale_before_dispatch, 1)
        self.assertEqual(stats.max_queue_depth, 1)

    def test_dispatch_lag_is_measured_for_loopback_request(self) -> None:
        received: list[int] = []
        request_seen = threading.Event()

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                received.append(int(self.rfile.read(int(self.headers["Content-Length"]))))
                request_seen.set()
                self.send_response(204)
                self.end_headers()

            def log_message(self, _format, *_args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server.daemon_threads = True
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        clock = StepClock()

        def dispatch(event: Arrival) -> None:
            request = Request(
                f"http://127.0.0.1:{server.server_port}/lag-fixture",
                data=str(event.index).encode(),
                method="POST",
            )
            with urlopen(request, timeout=2) as response:
                if response.status != 204:
                    raise AssertionError(f"unexpected loopback status {response.status}")

        handle = start_open_loop(
            Schedule(1, 1, (Bucket(0, 1),)),
            dispatch,
            RunConfig(workers=1, queue_capacity=1, max_dispatch_lag_ns=100_000_000),
            clock,
        )
        try:
            self.assertEqual(clock.advance_next(25_000_000), 0)
            self.assertTrue(request_seen.wait(timeout=2))
        finally:
            server.shutdown()
            server.server_close()
            server_thread.join(timeout=2)

        self.assertTrue(handle.wait(timeout=2))
        stats = handle.snapshot()
        self.assertEqual(received, [0])
        self.assertEqual(stats.dispatch_lag_count, 1)
        self.assertEqual(stats.dispatch_lag_total_ns, 25_000_000)
        self.assertEqual(stats.dispatch_lag_max_ns, 25_000_000)

    def test_cancel_stops_future_scheduling_without_waiting_for_next_deadline(self) -> None:
        clock = StepClock()
        dispatched: list[int] = []
        handle = start_open_loop(
            Schedule(2, 2, (Bucket(0, 1), Bucket(1, 1))),
            lambda event: dispatched.append(event.index),
            RunConfig(workers=1, queue_capacity=1, max_dispatch_lag_ns=100_000_000),
            clock,
        )
        self.assertEqual(clock.advance_next(0), 0)
        self.assertEqual(clock.requested.get(timeout=1), 1_000_000_000)
        handle.cancel()

        self.assertTrue(handle.wait(timeout=2))
        stats = handle.snapshot()
        self.assertEqual(stats.intended, 1)
        self.assertEqual(stats.unscheduled, 1)
        self.assertLessEqual(len(dispatched), 1)

    def test_scheduled_indexes_prepare_stable_distinct_pairs_and_idempotency_metadata(self) -> None:
        raw_manifest = {
            "schema_version": 1,
            "source": "open-bank-oss/perf/k6/money-path-write-benchmark",
            "currency": "CZK",
            "funding_amount": "1000000.00",
            "independent_account_ids": ["acct-a", "acct-b", "acct-c", "acct-d"],
            "contention_account_ids": ["contention-a", "contention-b"],
        }
        with tempfile.TemporaryDirectory() as temp_dir:
            binding, created = RunFixtureStore(
                pathlib.Path(temp_dir), "7a2fd5e1-4ad4-5e29-95c8-81d1f6b7939a"
            ).bind(FixtureManifest.parse(raw_manifest))
            self.assertTrue(created)
            clock = StepClock()
            prepared = []
            handle = start_fixture_open_loop(
                Schedule(1, 4, (Bucket(0, 4),)),
                binding,
                prepared.append,
                RunConfig(workers=1, queue_capacity=4, max_dispatch_lag_ns=10_000_000_000),
                clock,
            )
            for completed, expected_due in enumerate((0, 250_000_000, 500_000_000, 750_000_000), start=1):
                self.assertEqual(clock.advance_next(expected_due), expected_due)
                self.assertTrue(handle.wait_for_stats(lambda stats, threshold=completed: stats.completed >= threshold, timeout=2))
            self.assertTrue(handle.wait(timeout=2))

            again = [
                prepare_fixture_arrival(binding, Arrival(index, 0, index, 0, index * 250_000_000))
                for index in range(4)
            ]
            self.assertEqual(prepared, again)
            self.assertEqual([item.index for item in prepared], [0, 1, 2, 3])
            self.assertEqual(len({item.idempotency_key for item in prepared}), 4)
            allowed = set(raw_manifest["independent_account_ids"])
            for item in prepared:
                self.assertIn(item.source_account_id, allowed)
                self.assertIn(item.target_account_id, allowed)
                self.assertNotEqual(item.source_account_id, item.target_account_id)
                self.assertEqual(str(uuid.UUID(item.idempotency_key)), item.idempotency_key)

            other_binding, _ = RunFixtureStore(
                pathlib.Path(temp_dir), "2c1f35d3-183c-448b-94bb-5365c8fe01fc"
            ).bind(FixtureManifest.parse({**raw_manifest, "independent_account_ids": ["x", "y", "z", "w"]}))
            self.assertNotEqual(
                prepare_fixture_arrival(binding, Arrival(0, 0, 0, 0, 0)).idempotency_key,
                prepare_fixture_arrival(other_binding, Arrival(0, 0, 0, 0, 0)).idempotency_key,
            )


if __name__ == "__main__":
    unittest.main()
