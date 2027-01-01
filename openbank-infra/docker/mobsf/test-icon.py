# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Run the same CgBI conversion as MobSF's iOS icon analysis on the target architecture."""

import os
import platform
import struct
import subprocess
import tempfile
import zlib
from pathlib import Path

from PIL import Image


def chunk(kind, data):
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


arch = {"aarch64": "arm64", "x86_64": "amd64"}[platform.machine()]
tools = Path("/home/mobsf/Mobile-Security-Framework-MobSF/mobsf/StaticAnalyzer/tools/ios/CgbiPngFix")
converter = tools / f"CgbiPngFix_{arch}"
if os.getuid() == 0 or set(tools.glob("CgbiPngFix*")) != {converter}:
    raise SystemExit("Expected the runtime user and only the native converter")

# One opaque red pixel in Apple's BGRA order, with raw DEFLATE instead of a zlib wrapper.
icon = (
    b"\x89PNG\r\n\x1a\n"
    + chunk(b"CgBI", bytes.fromhex("40000002"))
    + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 6, 0, 0, 0))
    + chunk(b"IDAT", zlib.compress(bytes([0, 0, 0, 255, 255]))[2:-4])
    + chunk(b"IEND", b"")
)
with tempfile.TemporaryDirectory() as directory:
    source = Path(directory) / "icon.png"
    output = Path(directory) / "converted.png"
    source.write_bytes(icon)
    subprocess.run([converter, "-i", source, "-o", output], check=True, timeout=10)
    with Image.open(output) as image:
        if image.format != "PNG" or image.size != (1, 1) or image.convert("RGBA").getpixel((0, 0)) != (255, 0, 0, 255):
            raise SystemExit("Expected a single red pixel after CgBI conversion")
