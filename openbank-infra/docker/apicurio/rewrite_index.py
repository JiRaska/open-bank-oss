#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Point the Quarkus fast-jar class index at a replacement library.

`quarkus-application.dat` lists every jar with the directories it contains, and the
runner only looks up classes in listed directories. Replacing a jar therefore needs
its path changed and any directory the new version adds appended. Strings are stored
as a 2-byte length plus UTF-8 bytes, and the directory list as a 2-byte count.

Usage: rewrite_index.py INDEX OLD_PATH NEW_PATH NEW_JAR OUTPUT
"""
from __future__ import annotations

import struct
import sys
import zipfile
from pathlib import Path


def encode(text: str) -> bytes:
    raw = text.encode()
    return struct.pack(">H", len(raw)) + raw


def read_short(data: bytes, offset: int) -> int:
    return struct.unpack_from(">H", data, offset)[0]


def jar_directories(jar: str) -> set[str]:
    with zipfile.ZipFile(jar) as archive:
        return {
            name.rsplit("/", 1)[0]
            for name in archive.namelist()
            if "/" in name and not name.endswith("/") and not name.startswith("META-INF/versions/")
        }


def rewrite(data: bytes, old: str, new: str, directories: set[str]) -> bytes:
    if data.count(encode(old)) != 1:
        raise SystemExit(f"{old}: expected exactly one entry in the index")
    start = data.index(encode(old))
    after_path = start + len(encode(old))
    # Manifest fields sit between the path and the list, whose first entry is META-INF.
    list_start = data.index(encode("META-INF"), after_path) - 2
    count = read_short(data, list_start)
    offset = list_start + 2
    listed = []
    for _ in range(count):
        length = read_short(data, offset)
        listed.append(data[offset + 2 : offset + 2 + length].decode())
        offset += 2 + length
    # The next jar's path must follow, otherwise the list was misread.
    length = read_short(data, offset)
    following = data[offset + 2 : offset + 2 + length]
    if not (following.startswith(b"lib/") and following.endswith(b".jar")):
        raise SystemExit("the entry after the directory list is not a library path")
    merged = listed + sorted(directories - set(listed))
    print(f"{new}: {count} directories, {len(merged) - count} added")
    return b"".join(
        [
            data[:start],
            encode(new),
            data[after_path:list_start],
            struct.pack(">H", len(merged)),
            *map(encode, merged),
            data[offset:],
        ]
    )


def main() -> int:
    index, old, new, jar, output = sys.argv[1:]
    data = Path(index).read_bytes()
    Path(output).write_bytes(rewrite(data, old, new, jar_directories(jar)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
