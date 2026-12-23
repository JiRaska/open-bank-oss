#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Advance the pinned Debian snapshot before its signed metadata expires.

The build helper refuses expired metadata, so pins nobody advances stop every service
image build. This moves the two source URLs and three InRelease hashes together.

Merging new pins rebuilds and deploys every service on the golden runtime. The pins
therefore move only when the earliest deadline is near, not on every run. A pending refresh
that is still fresh is kept, so that an armed PR is not reset. The caller passes the pending
lock only for an armed PR: any other leftover gets a new snapshot, and so a new attempt, daily.

This script checks identity, dates and hashes. It does not verify the archive signature:
APT does that against the Debian keyring when the refresh PR builds the image.

Prints `action=none|keep|update`, the line the workflow reads.
"""
import argparse
from datetime import datetime, timedelta, timezone
from hashlib import sha256
import importlib.util
from pathlib import Path
import re
import sys

HERE = Path(__file__).resolve().parent
SOURCES = HERE / "debian-snapshot.sources"
REFRESH_BEFORE = timedelta(days=3)
# A snapshot import can finish after its nominal time. Never pin one that recent.
SETTLE = timedelta(hours=3)
# By now a refresh should have merged. Less time than this left on main needs a person.
ALERT_BEFORE = timedelta(hours=48)
URI_RE = re.compile(
    r"^(URIs: https://snapshot\.debian\.org/archive/(debian(?:-security)?)/)(\d{8}T\d{6}Z)/$", re.MULTILINE
)

_spec = importlib.util.spec_from_file_location("snapshot_freshness", HERE / "check-debian-snapshot-freshness.py")
freshness = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(freshness)


def earliest_deadline(lock, now, fetch):
    deadlines = []
    for suite, (digest, archive, timestamp) in freshness.pins(lock).items():
        deadlines.append(freshness.refresh_deadline(
            fetch(suite, archive, timestamp), suite, digest,
            freshness.snapshot_time(timestamp), now, allow_expired=True))
    return min(deadline for deadline in deadlines if deadline is not None)


def pinned_timestamp(lock):
    return freshness.pins(lock)["trixie"][2]


def candidate_timestamp(now):
    settled = now - SETTLE
    return settled.strftime("%Y%m%dT000000Z")


def render(sources, lock, timestamp, now, fetch):
    old = pinned_timestamp(lock)
    found = URI_RE.findall(sources)
    if sorted(match[1] for match in found) != ["debian", "debian-security"] or {match[2] for match in found} != {old}:
        raise ValueError("source URLs and checksum lock do not name the same snapshot")
    lines, deadlines = [], []
    for suite, archive in freshness.ARCHIVES.items():
        data = fetch(suite, archive, timestamp)
        digest = sha256(data).hexdigest()
        deadlines.append(freshness.refresh_deadline(
            data, suite, digest, freshness.snapshot_time(timestamp), now))
        lines.append(f"{digest}  snapshot.debian.org_archive_{archive}_{timestamp}_dists_{suite}_InRelease\n")
    new_lock = "".join(lines)
    freshness.pins(new_lock)
    deadline = min(value for value in deadlines if value is not None)
    return URI_RE.sub(rf"\g<1>{timestamp}/", sources), new_lock, deadline


def plan(sources, lock, pending, now, fetch, force=False):
    """Return (action, message, new sources, new lock)."""
    deadline = earliest_deadline(lock, now, fetch)
    current = pinned_timestamp(lock)
    if not force and deadline - now > REFRESH_BEFORE:
        return "none", f"{current} is valid until {deadline.isoformat()}; no refresh needed", None, None
    if not force and pending is not None and pinned_timestamp(pending) > current:
        pending_deadline = earliest_deadline(pending, now, fetch)
        if pending_deadline - now > REFRESH_BEFORE:
            return "keep", (f"{current} expires {deadline.isoformat()}; the open refresh to "
                            f"{pinned_timestamp(pending)} is valid until {pending_deadline.isoformat()}"), None, None
    timestamp = candidate_timestamp(now)
    if timestamp <= current:
        raise ValueError(f"no settled snapshot newer than {current} is available")
    new_sources, new_lock, new_deadline = render(sources, lock, timestamp, now, fetch)
    if new_deadline <= deadline or new_deadline - now <= REFRESH_BEFORE:
        raise ValueError(f"snapshot {timestamp} expires {new_deadline.isoformat()}, too soon to be a refresh; "
                         "the archive may be lagging")
    return "update", (f"{current} (expires {deadline.isoformat()}) -> {timestamp} "
                      f"(expires {new_deadline.isoformat()})"), new_sources, new_lock


def status(lock, now, fetch):
    """Return (state, message) for the pins on main."""
    deadline = earliest_deadline(lock, now, fetch)
    hours = int((deadline - now).total_seconds() // 3600)
    state = "ok" if deadline - now >= ALERT_BEFORE else "urgent"
    return state, f"{pinned_timestamp(lock)} expires {deadline.isoformat()} ({hours} hours left)"


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--pending-lock", type=Path, help="checksum lock from an already open refresh branch")
    parser.add_argument("--force", action="store_true", help="refresh even when the current pins are not near expiry")
    parser.add_argument("--status", action="store_true", help="only report how close the pins are to expiry")
    args = parser.parse_args()
    if args.status:
        state, message = status(freshness.LOCK.read_text(), datetime.now(timezone.utc), freshness.fetch)
        print(f"state={state}\nmessage={message}")
        return
    pending = args.pending_lock.read_text() if args.pending_lock else None
    action, message, sources, lock = plan(
        SOURCES.read_text(), freshness.LOCK.read_text(), pending,
        datetime.now(timezone.utc), freshness.fetch, args.force)
    if action == "update":
        SOURCES.write_text(sources)
        freshness.LOCK.write_text(lock)
    print(message, file=sys.stderr)
    print(f"action={action}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        sys.exit(1)
