# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Arithmetic and boundary tests for the ADR-0356 schedule artifact generator."""

from __future__ import annotations

import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "scripts"))
from adr_0356_soak_schedule import (  # noqa: E402
    PROFILE,
    arrivals_at,
    load_profile,
    manifest,
    validate_peak_starts,
)


ROOT = pathlib.Path(__file__).resolve().parents[2]


class SoakScheduleTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.profile, cls.profile_sha256 = load_profile(ROOT)
        cls.starts = validate_peak_starts(cls.profile, [2_400, 30_000, 60_000])

    def test_profile_is_exactly_72_hours_and_30_million_instructions(self) -> None:
        self.assertEqual(self.profile.duration_seconds, 72 * 60 * 60)
        self.assertEqual(self.profile.days, 3)
        self.assertEqual(self.profile.expected_instructions, 30_000_000)
        self.assertEqual(self.profile.instructions_per_day, 10_000_000)

    def test_each_day_totals_exactly_and_peak_seconds_are_constant(self) -> None:
        for day in range(self.profile.days):
            day_total = sum(
                arrivals_at(self.profile, self.starts, second)
                for second in range(self.profile.seconds_per_day)
            )
            self.assertEqual(day_total, self.profile.instructions_per_day, f"day {day}")
            for start in self.starts:
                peak_total = sum(
                    arrivals_at(self.profile, self.starts, second)
                    for second in range(start, start + self.profile.peak_duration_seconds)
                )
                self.assertEqual(peak_total, 900 * 2_315)

    def test_background_rate_is_integer_distributed_without_correction_bucket(self) -> None:
        background = [
            arrivals_at(self.profile, self.starts, second)
            for second in range(self.profile.seconds_per_day)
            if not any(start <= second < start + self.profile.peak_duration_seconds for start in self.starts)
        ]
        self.assertEqual(len(background), 83_700)
        self.assertEqual(sum(background), 3_749_500)
        self.assertEqual(set(background), {44, 45})
        self.assertEqual(background.count(45), 66_700)
        self.assertEqual(background.count(44), 17_000)

    def test_peak_start_and_end_boundaries(self) -> None:
        for start in self.starts:
            self.assertIn(arrivals_at(self.profile, self.starts, start - 1), {44, 45})
            self.assertEqual(arrivals_at(self.profile, self.starts, start), 2_315)
            self.assertEqual(arrivals_at(self.profile, self.starts, start + 899), 2_315)
            self.assertIn(arrivals_at(self.profile, self.starts, start + 900), {44, 45})

    def test_day_and_soak_boundaries(self) -> None:
        self.assertIn(arrivals_at(self.profile, self.starts, 0), {44, 45})
        self.assertIn(arrivals_at(self.profile, self.starts, 86_399), {44, 45})
        for invalid in (-1, 86_400):
            with self.assertRaises(ValueError):
                arrivals_at(self.profile, self.starts, invalid)

    def test_peak_starts_must_be_three_non_overlapping_windows_inside_day(self) -> None:
        for starts in ([0, 1], [0, 300, 600], [-1, 30_000, 60_000], [0, 30_000, 86_000]):
            with self.subTest(starts=starts), self.assertRaises(ValueError):
                validate_peak_starts(self.profile, list(starts))

    def test_profile_path_is_the_repository_contract(self) -> None:
        self.assertEqual(str(PROFILE), "perf/profiles/cz-current-account-5m-v1.yaml")

    def test_manifest_binds_exact_schedule_and_disclaims_qualification(self) -> None:
        data = manifest(self.profile, self.starts, self.profile_sha256)
        self.assertEqual(data["profile_id"], "cz-current-account-5m-v1")
        self.assertEqual(len(data["profile_sha256"]), 64)
        self.assertEqual(data["duration_seconds"], 259_200)
        self.assertEqual(data["expected_instruction_arrivals"], 30_000_000)
        self.assertEqual(data["buckets"], 259_200)
        self.assertFalse(data["qualification_claim"])
        self.assertEqual(
            [window["start_second_of_utc_day"] for window in data["peak_windows_per_day"]],
            list(self.starts),
        )
        self.assertTrue(all(window["expected_arrivals"] == 2_083_500
                            for window in data["peak_windows_per_day"]))
        self.assertEqual(data["background"]["integer_arrivals_per_second"], [44, 45])


if __name__ == "__main__":
    unittest.main()
