#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Offline tests for the snapshot refresh decision, using a fake archive."""
from datetime import datetime, timedelta, timezone
from email.utils import format_datetime
from hashlib import sha256
import importlib.util
from pathlib import Path
import unittest

HERE = Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("advance", HERE / "advance-debian-snapshot.py")
advance = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(advance)
freshness = advance.freshness


def release(suite, archive, timestamp, valid_days=7, codename=None):
    date = freshness.snapshot_time(timestamp) - timedelta(hours=6)
    text = f"Date: {format_datetime(date)}\nCodename: {codename or suite}\n"
    if suite != "trixie":
        text += f"Valid-Until: {format_datetime(date + timedelta(days=valid_days))}\n"
    return text.encode()


def lock_for(timestamp, fetch=release):
    return "".join(
        f"{sha256(fetch(suite, archive, timestamp)).hexdigest()}  "
        f"snapshot.debian.org_archive_{archive}_{timestamp}_dists_{suite}_InRelease\n"
        for suite, archive in freshness.ARCHIVES.items())


def sources_for(timestamp):
    return "".join(f"URIs: https://snapshot.debian.org/archive/{archive}/{timestamp}/\n"
                   for archive in ("debian", "debian-security"))


OLD = "20261220T000000Z"  # expires 2026-12-26 18:00 UTC in the fake archive


def at(day, hour=6):
    return datetime(2026, 12, day, hour, tzinfo=timezone.utc)


class AdvanceSnapshot(unittest.TestCase):
    def plan(self, now, pending=None, fetch=release, force=False, sources=None):
        return advance.plan(sources or sources_for(OLD), lock_for(OLD), pending, now, fetch, force)

    def test_far_deadline_is_left_alone(self):
        self.assertEqual(self.plan(at(22))[0], "none")

    def test_near_deadline_moves_every_pin_together(self):
        action, _, sources, lock = self.plan(at(24))
        self.assertEqual(action, "update")
        self.assertEqual(sources, sources_for("20261224T000000Z"))
        self.assertEqual(lock, lock_for("20261224T000000Z"))

    def test_expired_pins_still_recover(self):
        self.assertEqual(self.plan(at(30))[0], "update")

    def test_fresh_pending_refresh_is_kept(self):
        self.assertEqual(self.plan(at(25), pending=lock_for("20261224T000000Z"))[0], "keep")

    def test_pending_refresh_that_is_itself_expiring_is_replaced(self):
        action, _, _, lock = self.plan(at(29), pending=lock_for("20261224T000000Z"))
        self.assertEqual((action, lock), ("update", lock_for("20261229T000000Z")))

    def test_pending_refresh_not_newer_than_current_is_ignored(self):
        self.assertEqual(self.plan(at(24), pending=lock_for(OLD))[0], "update")

    def test_unsettled_midnight_snapshot_is_not_used(self):
        lock = self.plan(at(24, hour=1))[3]
        self.assertEqual(advance.pinned_timestamp(lock), "20261223T000000Z")

    def test_force_moves_early_but_never_backwards(self):
        self.assertEqual(self.plan(at(22), force=True)[0], "update")
        with self.assertRaisesRegex(ValueError, "no settled snapshot"):
            self.plan(at(20), force=True)

    def test_lagging_archive_is_an_error(self):
        def stale(suite, archive, timestamp):
            return release(suite, archive, timestamp, valid_days=7 if timestamp == OLD else 2)
        with self.assertRaisesRegex(ValueError, "too soon"):
            self.plan(at(24), fetch=stale)

    def test_new_deadline_inside_the_refresh_window_is_an_error(self):
        def short(suite, archive, timestamp):
            return release(suite, archive, timestamp, valid_days=7 if timestamp == OLD else 3.5)
        with self.assertRaisesRegex(ValueError, "too soon"):
            self.plan(at(24), fetch=short)

    def test_new_deadline_before_the_current_one_is_an_error(self):
        def shorter(suite, archive, timestamp):
            return release(suite, archive, timestamp, valid_days=7 if timestamp == OLD else 5)
        with self.assertRaisesRegex(ValueError, "too soon"):
            self.plan(at(21), fetch=shorter, force=True)

    def test_without_a_usable_pending_refresh_every_day_is_a_new_attempt(self):
        timestamps = [advance.pinned_timestamp(self.plan(at(day))[3]) for day in (24, 25, 26)]
        self.assertEqual(timestamps, ["20261224T000000Z", "20261225T000000Z", "20261226T000000Z"])

    def test_status_turns_urgent_48_hours_before_expiry(self):
        states = [advance.status(lock_for(OLD), now, release)[0] for now in (at(24, 18), at(24, 19), at(30))]
        self.assertEqual(states, ["ok", "urgent", "urgent"])

    def test_wrong_suite_is_an_error(self):
        def wrong(suite, archive, timestamp):
            return release(suite, archive, timestamp, codename=None if timestamp == OLD else "sid")
        with self.assertRaisesRegex(ValueError, "identity"):
            self.plan(at(24), fetch=wrong)

    def test_changed_bytes_at_the_current_pin_are_an_error(self):
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            self.plan(at(24), fetch=lambda *args: release(*args) + b"x")

    def test_sources_that_disagree_with_the_lock_are_an_error(self):
        with self.assertRaisesRegex(ValueError, "same snapshot"):
            self.plan(at(24), sources=sources_for("20261219T000000Z"))

    def test_committed_files_match_the_expected_shape(self):
        lock = freshness.LOCK.read_text()
        found = advance.URI_RE.findall(advance.SOURCES.read_text())
        self.assertEqual(len(found), 2)
        self.assertEqual({match[2] for match in found}, {advance.pinned_timestamp(lock)})

    def test_fetch_retries_then_reports_failure(self):
        calls, waits = [], []

        def broken(url, timeout):
            calls.append(url)
            raise OSError("unavailable")
        with self.assertRaises(OSError):
            freshness.fetch("trixie", "debian", OLD, opener=broken, sleep=waits.append)
        self.assertEqual((len(calls), len(waits)), (freshness.FETCH_ATTEMPTS, freshness.FETCH_ATTEMPTS - 1))


if __name__ == "__main__":
    unittest.main()
