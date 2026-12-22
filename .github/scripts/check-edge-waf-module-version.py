#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Is there a newer release of the WAF module than the one pinned in gateway.yaml?

The Composer image carries both the WAF engine and the rule set, and it is mounted as an image
volume, a field no dependency bot reads. Without this the rules would age silently.

Exit codes: 0 current, 10 newer release exists, anything else means it could not be established
(10 and not 1, because Python exits 1 when it crashes).
"""
import json
import re
import sys
import urllib.request
from pathlib import Path

GATEWAY = Path(__file__).resolve().parents[2] / "openbank-infra/gitops/components/envoy-gateway/gateway.yaml"
REPO = "tetratelabs/built-on-envoy/composer"


def newer(pinned: str, tags: list[str]) -> list[str]:
    key = lambda v: tuple(map(int, v.split(".")))
    released = [t for t in tags if re.fullmatch(r"\d+\.\d+\.\d+", t)]
    if pinned not in released:
        raise ValueError(f"the pinned release {pinned} is not in the registry's tag list")
    return sorted((t for t in released if key(t) > key(pinned)), key=key)


def fetch(url: str, headers: dict | None = None) -> dict:
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers or {}), timeout=30) as r:
        return json.load(r)


def main() -> int:
    if "--selftest" in sys.argv:
        tags = ["0.9.0", "0.17.0", "0.17.1", "0.18.0-dev", "0.18.0", "dev"]
        assert newer("0.17.0", tags) == ["0.17.1", "0.18.0"]
        assert newer("0.18.0", tags) == []
        try:
            newer("0.16.0", tags)
        except ValueError:
            print("selftest: 3/3")
            return 0
        print("SELFTEST FAIL: an unknown pin was accepted")
        return 1
    pinned = re.search(r"/ghcr/" + re.escape(REPO) + r":([\d.]+)@sha256:", GATEWAY.read_text())
    if not pinned:
        print("the module pin was not found in gateway.yaml")
        return 2
    try:
        token = fetch(f"https://ghcr.io/token?scope=repository:{REPO}:pull")["token"]
        tags = fetch(f"https://ghcr.io/v2/{REPO}/tags/list?n=1000", {"Authorization": f"Bearer {token}"})["tags"]
        found = newer(pinned[1], tags)
    except (OSError, KeyError, ValueError) as e:
        print(f"could not read the registry: {e}")
        return 2
    print(f"pinned {pinned[1]}, newer: {', '.join(found) or 'none'}")
    return 10 if found else 0


if __name__ == "__main__":
    sys.exit(main())
