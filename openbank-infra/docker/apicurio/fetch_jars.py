#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Download the pinned Netty, Avro and Kafka client jars and check them against jars.sha256."""
from __future__ import annotations

import hashlib
import sys
import urllib.request
from pathlib import Path

NETTY = "4.1.137.Final"
AVRO = "1.11.4"
KAFKA = "4.3.2"


def url_for(name: str) -> str:
    if name.startswith("netty-"):
        artifact = name[: -len(f"-{NETTY}.jar")]
        return f"https://repo1.maven.org/maven2/io/netty/{artifact}/{NETTY}/{name}"
    if name == f"avro-{AVRO}.jar":
        return f"https://repo1.maven.org/maven2/org/apache/avro/avro/{AVRO}/{name}"
    if name == f"kafka-clients-{KAFKA}.jar":
        return f"https://repo1.maven.org/maven2/org/apache/kafka/kafka-clients/{KAFKA}/{name}"
    raise SystemExit(f"unexpected jar name: {name}")


def main() -> int:
    checksums = Path(sys.argv[1])
    dest = Path(sys.argv[2])
    dest.mkdir(parents=True, exist_ok=True)
    for line in checksums.read_text().splitlines():
        if not line.strip():
            continue
        digest, name = line.split()
        target = dest / name
        urllib.request.urlretrieve(url_for(name), target)
        got = hashlib.sha256(target.read_bytes()).hexdigest()
        if got != digest:
            print(f"{name}: sha256 {got} != {digest}", file=sys.stderr)
            return 1
        print(f"ok {name}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
