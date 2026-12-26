#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Point the Apicurio runner Class-Path at the patched Netty, Avro and Kafka client jars."""
from __future__ import annotations

import sys
import zipfile
from pathlib import Path

RUNNER = "apicurio-registry-storage-sql-2.6.2.Final-runner.jar"


def unfold(text: str) -> str:
    return text.replace("\r\n ", "").replace("\n ", "")


def fold(text: str) -> str:
    out = []
    for line in text.replace("\r\n", "\n").split("\n"):
        if line == "":
            continue
        raw = line.encode()
        if len(raw) <= 70:
            out.append(line)
            continue
        out.append(raw[:70].decode())
        rest = raw[70:]
        while rest:
            out.append(" " + rest[:69].decode())
            rest = rest[69:]
    return "\r\n".join(out) + "\r\n"


def main() -> int:
    src = Path(sys.argv[1])
    dst = Path(sys.argv[2])
    with zipfile.ZipFile(src) as zin:
        manifest = unfold(zin.read("META-INF/MANIFEST.MF").decode())
        rewritten = manifest.replace("4.1.108.Final", "4.1.137.Final").replace(
            "avro-1.11.3.jar", "avro-1.11.4.jar"
        ).replace("kafka-clients-3.5.1.jar", "kafka-clients-4.3.2.jar")
        if "4.1.108" in rewritten or "avro-1.11.3" in rewritten or "kafka-clients-3.5.1" in rewritten:
            print("manifest still names an unpatched jar", file=sys.stderr)
            return 1
        if (
            rewritten.count("4.1.137.Final") != 14
            or "avro-1.11.4.jar" not in rewritten
            or rewritten.count("kafka-clients-4.3.2.jar") != 1
        ):
            print("manifest rewrite missed a Netty, Avro or Kafka entry", file=sys.stderr)
            return 1
        folded = fold(rewritten)
        with zipfile.ZipFile(dst, "w") as zout:
            for item in zin.infolist():
                data = folded.encode() if item.filename == "META-INF/MANIFEST.MF" else zin.read(item.filename)
                zout.writestr(item, data)
    print(f"rewrote {RUNNER}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
