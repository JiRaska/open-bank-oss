#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Check the signed refresh deadlines of the exact archived APT indexes.

APT verifies the archive signatures and pinned hashes when building. This separate
check reads only the same pinned bytes, and keeps historical rebuilds possible
without treating expired security metadata as fresh delivery evidence.
"""
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
from hashlib import sha256
from pathlib import Path
import re
import sys
from time import sleep as wait
from urllib.request import urlopen

LOCK = Path(__file__).with_name("debian-snapshot.sha256")
ARCHIVES = {"trixie": "debian", "trixie-updates": "debian", "trixie-security": "debian-security"}
PIN_RE = re.compile(
    r"([0-9a-f]{64})  snapshot\.debian\.org_archive_(debian(?:-security)?)_"
    r"(\d{8}T\d{6}Z)_dists_(trixie(?:-updates|-security)?)_InRelease"
)
MAX_RELEASE_BYTES = 1_000_000
FETCH_ATTEMPTS = 4


def pins(text):
    seen = {}
    for line in text.splitlines():
        match = PIN_RE.fullmatch(line)
        if match is None:
            raise ValueError("malformed snapshot checksum")
        digest, archive, timestamp, suite = match.groups()
        if suite in seen or ARCHIVES[suite] != archive:
            raise ValueError("duplicate or invalid Debian snapshot suite")
        seen[suite] = (digest, archive, timestamp)
    if set(seen) != set(ARCHIVES) or len({pin[2] for pin in seen.values()}) != 1:
        raise ValueError("all three suites must share one snapshot timestamp")
    return seen


def refresh_deadline(data, suite, digest, snapshot, now, allow_expired=False):
    if sha256(data).hexdigest() != digest:
        raise ValueError(f"{suite}: signed release checksum mismatch")
    text = data.decode("utf-8")
    dates = re.findall(r"^Date: (.+)$", text, re.MULTILINE)
    codenames = re.findall(r"^Codename: (.+)$", text, re.MULTILINE)
    expiries = re.findall(r"^Valid-Until: (.+)$", text, re.MULTILINE)
    if codenames != [suite] or len(dates) != 1:
        raise ValueError(f"{suite}: malformed release identity")
    if not parsedate_to_datetime(dates[0]) <= snapshot <= now:
        raise ValueError(f"{suite}: invalid release/snapshot date")
    if suite == "trixie" and not expiries:
        return None  # Debian stable release metadata need not declare an expiry.
    if len(expiries) != 1:
        raise ValueError(f"{suite}: missing or duplicate signed refresh deadline")
    deadline = parsedate_to_datetime(expiries[0])
    if deadline <= snapshot:
        raise ValueError(f"{suite}: release metadata was already expired at the selected snapshot")
    if now >= deadline and not allow_expired:
        raise ValueError(f"{suite}: archived signed metadata expired {deadline.isoformat()}; refresh snapshot pins")
    return deadline


def fetch(suite, archive, timestamp, opener=urlopen, sleep=wait):
    """Read one signed release file. Every image build depends on this read, so retry it."""
    url = f"https://snapshot.debian.org/archive/{archive}/{timestamp}/dists/{suite}/InRelease"
    for attempt in range(1, FETCH_ATTEMPTS + 1):
        try:
            with opener(url, timeout=30) as response:
                data = response.read(MAX_RELEASE_BYTES + 1)
            break
        except OSError:
            if attempt == FETCH_ATTEMPTS:
                raise
            sleep(5 * attempt)
    if len(data) > MAX_RELEASE_BYTES:
        raise ValueError(f"{suite}: release metadata exceeds size cap")
    return data


def snapshot_time(timestamp):
    return datetime.strptime(timestamp, "%Y%m%dT%H%M%SZ").replace(tzinfo=timezone.utc)


def self_test():
    now = datetime(2026, 12, 21, tzinfo=timezone.utc)
    snapshot = datetime(2026, 12, 20, tzinfo=timezone.utc)
    valid = (b"Date: Sat, 19 Dec 2026 17:52:34 UTC\n"
             b"Codename: trixie-security\n"
             b"Valid-Until: Sat, 26 Dec 2026 17:52:34 UTC\n")
    digest = sha256(valid).hexdigest()
    assert refresh_deadline(valid, "trixie-security", digest, snapshot, now) > now
    invalid = (
        (valid, "0" * 64, now),
        (valid, digest, datetime(2026, 12, 27, tzinfo=timezone.utc)),
        (valid.replace(b"Valid-Until", b"Ignored"), None, now),
        (valid.replace(b"trixie-security", b"other"), None, now),
        (valid.replace(b"26 Dec", b"19 Dec"), None, now),
    )
    for data, expected, time in invalid:
        try:
            refresh_deadline(data, "trixie-security", expected or sha256(data).hexdigest(), snapshot, time)
        except ValueError:
            continue
        raise AssertionError("invalid or expired snapshot accepted")
    expired = datetime(2026, 12, 27, tzinfo=timezone.utc)
    assert refresh_deadline(valid, "trixie-security", digest, snapshot, expired, allow_expired=True) < expired
    for data, expected, time in (invalid[0], invalid[2], invalid[3], invalid[4]):
        try:
            refresh_deadline(data, "trixie-security", expected or sha256(data).hexdigest(),
                             snapshot, time, allow_expired=True)
        except ValueError:
            continue
        raise AssertionError("historical mode accepted an invalid snapshot")
    lock = LOCK.read_text()
    parsed = pins(lock)
    assert set(parsed) == set(ARCHIVES)
    timestamp = parsed["trixie-security"][2]
    mixed = lock.replace(f"debian-security_{timestamp}", "debian-security_20000101T000000Z")
    for malformed in (lock.splitlines()[0], lock + lock.splitlines()[0] + "\n", mixed):
        try:
            pins(malformed)
        except ValueError:
            continue
        raise AssertionError("incomplete, duplicate or mixed snapshot pins accepted")
    print("PASS snapshot freshness self-test: fresh and historical metadata, twelve negative controls")


def main(allow_expired=False):
    now = datetime.now(timezone.utc)
    for suite, (digest, archive, timestamp) in pins(LOCK.read_text()).items():
        data = fetch(suite, archive, timestamp)
        deadline = refresh_deadline(data, suite, digest, snapshot_time(timestamp), now, allow_expired=allow_expired)
        print(f"{suite}: {timestamp}; refresh deadline {deadline.isoformat() if deadline else 'not declared'}")
    if allow_expired:
        print("Historical rebuild: signed release identity and hashes checked; expiry may be past.")
    else:
        print("All Debian snapshot metadata is within its signed freshness window.")


if __name__ == "__main__":
    try:
        if sys.argv[1:] == ["--self-test"]:
            self_test()
        elif not sys.argv[1:]:
            main()
        elif sys.argv[1:] == ["--allow-expired"]:
            main(allow_expired=True)
        else:
            raise ValueError("unsupported argument")
    except (OSError, ValueError, UnicodeError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        sys.exit(1)
