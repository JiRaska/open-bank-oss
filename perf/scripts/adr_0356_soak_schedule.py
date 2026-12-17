#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Emit the exact per-second instruction budget for the proposed ADR-0356 soak.

This creates a schedule artifact only. It does not send requests, choose approved peak
times, provision infrastructure, or claim that a workload is executable or qualified.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import pathlib
import sys
from dataclasses import dataclass
from itertools import pairwise
from typing import TextIO

try:
    import yaml
except ImportError:  # pragma: no cover - same dependency as check-capacity-profile.py
    print("adr_0356_soak_schedule: PyYAML is required", file=sys.stderr)
    raise SystemExit(1) from None


PROFILE = pathlib.Path("perf/profiles/cz-current-account-5m-v1.yaml")


@dataclass(frozen=True)
class SoakProfile:
    seconds_per_day: int
    duration_seconds: int
    expected_instructions: int
    instructions_per_day: int
    peak_windows_per_day: int
    peak_duration_seconds: int
    peak_rate: int
    remaining_instructions_per_day: int

    @property
    def days(self) -> int:
        return self.duration_seconds // self.seconds_per_day

    @property
    def background_seconds_per_day(self) -> int:
        return self.seconds_per_day - self.peak_windows_per_day * self.peak_duration_seconds


def load_profile(root: pathlib.Path) -> tuple[SoakProfile, str]:
    path = root / PROFILE
    try:
        profile_bytes = path.read_bytes()
        doc = yaml.safe_load(profile_bytes)
        business = doc["business_volume"]
        rates = business["rates"]
        soak = doc["scenarios"]["soak"]
        result = SoakProfile(
            seconds_per_day=rates["seconds_per_day"],
            duration_seconds=soak["duration_seconds"],
            expected_instructions=soak["expected_instructions"],
            instructions_per_day=business["instructions_per_day"],
            peak_windows_per_day=soak["peak_windows_per_day"],
            peak_duration_seconds=soak["peak_window_duration_seconds"],
            peak_rate=soak["peak_instructions_per_second"],
            remaining_instructions_per_day=soak["remaining_daily_instructions"],
        )
    except (OSError, KeyError, TypeError, yaml.YAMLError) as exc:
        raise ValueError(f"cannot read soak inputs from {path}: {exc}") from exc

    if any(isinstance(value, bool) or not isinstance(value, int) or value <= 0
           for value in result.__dict__.values()):
        raise ValueError("soak profile values must all be positive integers")
    if result.duration_seconds % result.seconds_per_day:
        raise ValueError("soak duration must contain whole days")
    if result.expected_instructions != result.instructions_per_day * result.days:
        raise ValueError("soak total must equal instructions per day × duration in days")
    if result.peak_windows_per_day * result.peak_duration_seconds >= result.seconds_per_day:
        raise ValueError("peak windows must leave at least one background second per day")
    peak_instructions = (
        result.peak_windows_per_day * result.peak_duration_seconds * result.peak_rate
    )
    if result.remaining_instructions_per_day != result.instructions_per_day - peak_instructions:
        raise ValueError("remaining daily instructions do not reconcile with the peak windows")
    return result, hashlib.sha256(profile_bytes).hexdigest()


def validate_peak_starts(profile: SoakProfile, starts: list[int]) -> tuple[int, ...]:
    if len(starts) != profile.peak_windows_per_day:
        raise ValueError(f"provide exactly {profile.peak_windows_per_day} peak starts")
    if any(isinstance(start, bool) or not isinstance(start, int) for start in starts):
        raise ValueError("peak starts must be integer seconds since the day boundary")
    ordered = tuple(sorted(starts))
    for start in ordered:
        if start < 0 or start + profile.peak_duration_seconds > profile.seconds_per_day:
            raise ValueError("each peak window must fit entirely inside its day")
    for previous, current in pairwise(ordered):
        if current < previous + profile.peak_duration_seconds:
            raise ValueError("peak windows must not overlap")
    return ordered


def arrivals_at(profile: SoakProfile, starts: tuple[int, ...], second_of_day: int) -> int:
    if isinstance(second_of_day, bool) or not isinstance(second_of_day, int):
        raise ValueError("second_of_day must be an integer")
    if not 0 <= second_of_day < profile.seconds_per_day:
        raise ValueError("second_of_day must be within one day")

    for start in starts:
        if start <= second_of_day < start + profile.peak_duration_seconds:
            return profile.peak_rate

    # Distribute the daily background count across all non-peak seconds by integer
    # cumulative division. Each bucket is floor(rate) or ceil(rate), and the day sums
    # exactly without floating-point rounding or a trailing correction burst.
    elapsed_background = second_of_day - sum(
        max(0, min(second_of_day, start + profile.peak_duration_seconds) - start)
        for start in starts
    )
    total_seconds = profile.background_seconds_per_day
    total_instructions = profile.remaining_instructions_per_day
    return (
        ((elapsed_background + 1) * total_instructions) // total_seconds
        - (elapsed_background * total_instructions) // total_seconds
    )


def manifest(profile: SoakProfile, starts: tuple[int, ...], profile_sha256: str) -> dict:
    peak_arrivals = profile.peak_duration_seconds * profile.peak_rate
    return {
        "record_type": "manifest",
        "schema_version": 1,
        "profile_id": "cz-current-account-5m-v1",
        "profile_sha256": profile_sha256,
        "evidence_class": "proposed-schedule-artifact-only",
        "qualification_claim": False,
        "duration_seconds": profile.duration_seconds,
        "duration_days": profile.days,
        "expected_instruction_arrivals": profile.expected_instructions,
        "buckets": profile.duration_seconds,
        "bucket_semantics": "arrivals within the elapsed-second interval; a future runner must pace within each interval",
        "seconds_per_day": profile.seconds_per_day,
        "instructions_per_day": profile.instructions_per_day,
        "peak_windows_per_day": [
            {
                "start_second_of_utc_day": start,
                "duration_seconds": profile.peak_duration_seconds,
                "rate_per_second": profile.peak_rate,
                "expected_arrivals": peak_arrivals,
            }
            for start in starts
        ],
        "background": {
            "seconds_per_day": profile.background_seconds_per_day,
            "instructions_per_day": profile.remaining_instructions_per_day,
            "integer_arrivals_per_second": [
                profile.remaining_instructions_per_day // profile.background_seconds_per_day,
                (profile.remaining_instructions_per_day + profile.background_seconds_per_day - 1)
                // profile.background_seconds_per_day,
            ],
            "distribution": "cumulative-integer-floor-difference; reset at each UTC day boundary",
        },
    }


def write_schedule(
    profile: SoakProfile, starts: tuple[int, ...], profile_sha256: str, output: TextIO
) -> None:
    output.write(json.dumps(manifest(profile, starts, profile_sha256), sort_keys=True) + "\n")
    for elapsed in range(profile.duration_seconds):
        day_second = elapsed % profile.seconds_per_day
        record = {
            "record_type": "bucket",
            "elapsed_second": elapsed,
            "instruction_arrivals": arrivals_at(profile, starts, day_second),
        }
        output.write(json.dumps(record, sort_keys=True) + "\n")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=pathlib.Path, default=pathlib.Path.cwd(),
                        help="repository root (default: current directory)")
    parser.add_argument("--peak-start-second", type=int, action="append", required=True,
                        help="approved start offset in seconds from each UTC day boundary; repeat once per peak")
    parser.add_argument("--output", type=pathlib.Path, required=True,
                        help="new CSV path; existing files are never overwritten")
    args = parser.parse_args(argv)

    try:
        profile, profile_sha256 = load_profile(args.root)
        starts = validate_peak_starts(profile, args.peak_start_second)
        with args.output.open("x", encoding="utf-8", newline="") as handle:
            write_schedule(profile, starts, profile_sha256, handle)
    except (OSError, ValueError) as exc:
        print(f"adr_0356_soak_schedule: {exc}", file=sys.stderr)
        return 2

    print(
        f"wrote a manifest and {profile.duration_seconds:,} one-second buckets for "
        f"{profile.expected_instructions:,} scheduled instruction arrivals; "
        "schedule only, not a load run or qualification evidence",
        file=sys.stderr,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
