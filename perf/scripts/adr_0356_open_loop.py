# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Bounded open-loop schedule core for the proposed ADR-0356 soak.

This module validates the schedule artifact before starting and offers each intended arrival
at its absolute monotonic deadline. It deliberately has no HTTP target or production request
adapter; callers supply dispatch behavior only after that workload and its local-only guard are
reviewed.
"""

from __future__ import annotations

import hashlib
import json
import pathlib
import queue
import threading
import time
import uuid
from collections.abc import Callable
from dataclasses import dataclass
from typing import Protocol, TextIO

from adr_0356_fixture_handoff import FixtureBinding
from adr_0356_soak_schedule import arrivals_at, load_profile, validate_peak_starts

NANOSECONDS_PER_SECOND = 1_000_000_000


@dataclass(frozen=True)
class Bucket:
    elapsed_second: int
    arrivals: int


@dataclass(frozen=True)
class Arrival:
    index: int
    elapsed_second: int
    within_bucket_index: int
    due_offset_ns: int
    due_ns: int


@dataclass(frozen=True)
class Schedule:
    duration_seconds: int
    expected_arrivals: int
    buckets: tuple[Bucket, ...]

    def validate(self) -> None:
        if self.duration_seconds <= 0 or len(self.buckets) != self.duration_seconds:
            raise ValueError("schedule duration must match its one-second bucket count")
        total = 0
        for expected_second, bucket in enumerate(self.buckets):
            if bucket.elapsed_second != expected_second:
                raise ValueError(f"bucket index {bucket.elapsed_second} is out of order; expected {expected_second}")
            if bucket.arrivals < 0:
                raise ValueError("bucket arrivals cannot be negative")
            total += bucket.arrivals
        if total != self.expected_arrivals:
            raise ValueError(f"bucket total {total} does not match manifest total {self.expected_arrivals}")

    def arrivals_from(self, start_ns: int):
        """Yield all planned arrivals in index order using absolute offsets from start_ns."""
        index = 0
        for bucket in self.buckets:
            for within in range(bucket.arrivals):
                within_offset = within * NANOSECONDS_PER_SECOND // bucket.arrivals
                offset = bucket.elapsed_second * NANOSECONDS_PER_SECOND + within_offset
                yield Arrival(index, bucket.elapsed_second, within, offset, start_ns + offset)
                index += 1


@dataclass(frozen=True)
class PreparedArrival:
    """Deterministic request metadata only; this core does not send bank transactions."""

    index: int
    due_ns: int
    source_account_id: str
    target_account_id: str
    idempotency_key: str


def prepare_fixture_arrival(binding: FixtureBinding, arrival: Arrival) -> PreparedArrival:
    """Choose a stable distinct fixture pair and UUID idempotency key for one scheduled index."""
    if len(binding.independent_account_ids) < 2:
        raise ValueError("fixture binding needs at least two independent account IDs")
    if arrival.index < 0:
        raise ValueError("arrival index cannot be negative")
    seed = f"{binding.run_id}:{binding.manifest_sha256}:{arrival.index}".encode()
    digest = hashlib.sha256(seed).digest()
    count = len(binding.independent_account_ids)
    source_index = int.from_bytes(digest[:8], "big") % count
    target_offset = 1 + int.from_bytes(digest[8:16], "big") % (count - 1)
    target_index = (source_index + target_offset) % count
    source = binding.independent_account_ids[source_index]
    target = binding.independent_account_ids[target_index]
    if source == target:
        raise AssertionError("pair selection must yield distinct accounts")
    idempotency_key = str(uuid.uuid5(uuid.UUID(binding.run_id), f"{binding.manifest_sha256}:{arrival.index}"))
    return PreparedArrival(arrival.index, arrival.due_ns, source, target, idempotency_key)


def load_adr0356_schedule(stream: TextIO, repo_root: pathlib.Path) -> Schedule:
    """Read and fully validate an ADR-0356 JSONL schedule before returning it to a runner."""
    try:
        first = stream.readline()
        manifest = json.loads(first)
        if not isinstance(manifest, dict) or manifest.get("record_type") != "manifest":
            raise ValueError("first JSONL record must be the manifest")
        profile, profile_sha256 = load_profile(repo_root)
        raw_windows = manifest.get("peak_windows_per_day")
        if not isinstance(raw_windows, list):
            raise TypeError("manifest peak_windows_per_day must be a list")
        starts = validate_peak_starts(
            profile,
            [window["start_second_of_utc_day"] for window in raw_windows if isinstance(window, dict)],
        )
        from adr_0356_soak_schedule import manifest as build_manifest

        expected_manifest = build_manifest(profile, starts, profile_sha256)
        if manifest != expected_manifest:
            raise ValueError("manifest does not match the current proposed ADR-0356 profile and schedule schema")

        buckets: list[Bucket] = []
        total = 0
        for expected_second, line in enumerate(stream):
            record = json.loads(line)
            if not isinstance(record, dict) or record.get("record_type") != "bucket":
                raise ValueError(f"record {expected_second + 2} must be a bucket")
            if record.get("elapsed_second") != expected_second:
                raise ValueError(f"bucket {expected_second} has an unexpected elapsed_second")
            arrivals = record.get("instruction_arrivals")
            if isinstance(arrivals, bool) or not isinstance(arrivals, int) or arrivals < 0:
                raise ValueError(f"bucket {expected_second} arrivals must be a non-negative integer")
            expected_arrivals = arrivals_at(profile, starts, expected_second % profile.seconds_per_day)
            if arrivals != expected_arrivals:
                raise ValueError(f"bucket {expected_second} does not match the manifest's exact arrival schedule")
            buckets.append(Bucket(expected_second, arrivals))
            total += arrivals
        schedule = Schedule(profile.duration_seconds, total, tuple(buckets))
        schedule.validate()
        if total != profile.expected_instructions:
            raise ValueError("schedule total does not match the proposed profile")
        return schedule
    except (OSError, KeyError, TypeError, json.JSONDecodeError) as exc:
        raise ValueError(f"invalid ADR-0356 JSONL schedule: {exc}") from exc


class Clock(Protocol):
    def now_ns(self) -> int: ...

    def wait_until_ns(self, deadline_ns: int, cancelled: threading.Event) -> bool: ...


class MonotonicClock:
    def now_ns(self) -> int:
        return time.monotonic_ns()

    def wait_until_ns(self, deadline_ns: int, cancelled: threading.Event) -> bool:
        remaining_ns = deadline_ns - self.now_ns()
        if remaining_ns > 0 and cancelled.wait(remaining_ns / NANOSECONDS_PER_SECOND):
            return False
        return not cancelled.is_set()


@dataclass(frozen=True)
class RunConfig:
    workers: int
    queue_capacity: int
    max_dispatch_lag_ns: int

    def validate(self) -> None:
        if self.workers <= 0 or self.queue_capacity <= 0:
            raise ValueError("workers and queue_capacity must be positive")
        if self.max_dispatch_lag_ns < 0:
            raise ValueError("max_dispatch_lag_ns cannot be negative")


@dataclass(frozen=True)
class RunStats:
    intended: int = 0
    enqueued: int = 0
    dispatch_started: int = 0
    completed: int = 0
    failed: int = 0
    late_at_scheduler: int = 0
    queue_full_dropped: int = 0
    stale_before_dispatch: int = 0
    unscheduled: int = 0
    max_queue_depth: int = 0
    dispatch_lag_count: int = 0
    dispatch_lag_total_ns: int = 0
    dispatch_lag_max_ns: int = 0
    cancelled_before_enqueue: int = 0
    cancelled_before_dispatch: int = 0


class _Stats:
    def __init__(self) -> None:
        self._condition = threading.Condition()
        self._values = {field: 0 for field in RunStats.__dataclass_fields__}

    def add(self, field: str, amount: int = 1) -> None:
        with self._condition:
            self._values[field] += amount
            self._condition.notify_all()

    def observe_lag(self, lag_ns: int) -> None:
        with self._condition:
            self._values["dispatch_lag_count"] += 1
            self._values["dispatch_lag_total_ns"] += lag_ns
            self._values["dispatch_lag_max_ns"] = max(self._values["dispatch_lag_max_ns"], lag_ns)
            self._condition.notify_all()

    def max_queue(self, depth: int) -> None:
        with self._condition:
            self._values["max_queue_depth"] = max(self._values["max_queue_depth"], depth)
            self._condition.notify_all()

    def snapshot(self) -> RunStats:
        with self._condition:
            return RunStats(**self._values)

    def wait_for_intended(self, count: int, timeout: float | None = None) -> bool:
        with self._condition:
            return self._condition.wait_for(lambda: self._values["intended"] >= count, timeout)

    def wait_for(self, predicate: Callable[[RunStats], bool], timeout: float | None = None) -> bool:
        with self._condition:
            return self._condition.wait_for(lambda: predicate(RunStats(**self._values)), timeout)


class RunHandle:
    """A bounded run handle exposing progress without retaining per-arrival samples."""

    def __init__(self, stats: _Stats, done: threading.Event, cancelled: threading.Event):
        self._stats = stats
        self._done = done
        self._cancelled = cancelled

    def snapshot(self) -> RunStats:
        return self._stats.snapshot()

    def wait_for_intended(self, count: int, timeout: float | None = None) -> bool:
        return self._stats.wait_for_intended(count, timeout)

    def wait_for_stats(self, predicate: Callable[[RunStats], bool], timeout: float | None = None) -> bool:
        return self._stats.wait_for(predicate, timeout)

    def cancel(self) -> None:
        self._cancelled.set()

    def wait(self, timeout: float | None = None) -> bool:
        self._done.wait(timeout)
        return self._done.is_set()


_STOP = object()


def start_open_loop(
    schedule: Schedule,
    dispatch: Callable[[Arrival], None],
    config: RunConfig,
    clock: Clock | None = None,
) -> RunHandle:
    """Start bounded open-loop scheduling; late arrivals are dropped, never burst-caught-up."""
    schedule.validate()
    config.validate()
    clock = clock or MonotonicClock()
    pending: queue.Queue[Arrival | object] = queue.Queue(maxsize=config.queue_capacity)
    stats = _Stats()
    done = threading.Event()
    cancelled = threading.Event()
    start_ns = clock.now_ns()

    def worker() -> None:
        while True:
            item = pending.get()
            try:
                if item is _STOP:
                    return
                assert isinstance(item, Arrival)
                if cancelled.is_set():
                    stats.add("cancelled_before_dispatch")
                    continue
                lag_ns = max(0, clock.now_ns() - item.due_ns)
                if lag_ns > config.max_dispatch_lag_ns:
                    stats.add("stale_before_dispatch")
                    continue
                stats.observe_lag(lag_ns)
                stats.add("dispatch_started")
                try:
                    dispatch(item)
                except Exception:  # noqa: BLE001 - mark arbitrary adapter failures without killing a worker.
                    stats.add("failed")
                else:
                    stats.add("completed")
            finally:
                pending.task_done()

    workers = [threading.Thread(target=worker, name=f"adr0356-open-loop-{i}") for i in range(config.workers)]
    for thread in workers:
        thread.start()

    def run() -> None:
        try:
            for arrival in schedule.arrivals_from(start_ns):
                if not clock.wait_until_ns(arrival.due_ns, cancelled):
                    break
                stats.add("intended")
                if cancelled.is_set():
                    stats.add("cancelled_before_enqueue")
                    break
                scheduler_lag = max(0, clock.now_ns() - arrival.due_ns)
                if scheduler_lag > config.max_dispatch_lag_ns:
                    stats.add("late_at_scheduler")
                    continue
                try:
                    pending.put_nowait(arrival)
                except queue.Full:
                    stats.add("queue_full_dropped")
                else:
                    stats.add("enqueued")
                    stats.max_queue(pending.qsize())
        finally:
            stats.add("unscheduled", schedule.expected_arrivals - stats.snapshot().intended)
            for _ in workers:
                pending.put(_STOP)
            for thread in workers:
                thread.join()
            done.set()

    thread = threading.Thread(target=run, name="adr0356-open-loop-scheduler")
    thread.start()
    return RunHandle(stats, done, cancelled)


def start_fixture_open_loop(
    schedule: Schedule,
    binding: FixtureBinding,
    dispatch: Callable[[PreparedArrival], None],
    config: RunConfig,
    clock: Clock | None = None,
) -> RunHandle:
    """Bind scheduled indexes to one immutable fixture run before dispatching metadata."""
    if not isinstance(binding, FixtureBinding):
        raise TypeError("a validated immutable fixture binding is required")
    if len(binding.independent_account_ids) < 2:
        raise ValueError("fixture binding needs at least two independent account IDs")

    def prepare_and_dispatch(arrival: Arrival) -> None:
        dispatch(prepare_fixture_arrival(binding, arrival))

    return start_open_loop(schedule, prepare_and_dispatch, config, clock)


def schedule_file(path: pathlib.Path, repo_root: pathlib.Path) -> Schedule:
    with path.open(encoding="utf-8") as source:
        return load_adr0356_schedule(source, repo_root)
