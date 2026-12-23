#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Fail when a Kotlin test names a container image that hosted prewarm cannot pin."""

from __future__ import annotations

import argparse
import re
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
INVENTORY = ROOT / ".github/testcontainers-public-images.tsv"
IMAGE_RE = re.compile(
    r"""(?:DockerImageName\.parse|PostgreSQLContainer|GenericContainer|KafkaContainer|RedpandaContainer)"""
    r"""\s*(?:<[^>]*>)?\s*\(\s*"([^"]+)"|"""
    r"""const val \w*IMAGE\w*\s*=\s*"([^"]+)"|"""
    r"""(?:const val \w*IMAGE\w*\s*=\s*"([^"]+)"\s*\+\s*"([^"]+)")"""
)
DIGEST_RE = re.compile(r"^[0-9a-f]{64}$")


def load_inventory(path: Path) -> dict[str, str]:
    images: dict[str, str] = {}
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("canonical\t"):
            continue
        parts = line.split("\t")
        if len(parts) != 5:
            raise SystemExit(f"inventory row must have 5 columns: {raw}")
        canonical, aliases, _mirror, _upstream, digest = parts
        if not DIGEST_RE.fullmatch(digest):
            raise SystemExit(f"inventory digest is not sha256 hex: {canonical}")
        for name in [canonical, *aliases.split(",")]:
            if name:
                images[name] = digest
                images[f"{name}@sha256:{digest}"] = digest
    return images


def kotlin_files(root: Path) -> list[Path]:
    files: list[Path] = []
    for path in root.rglob("*.kt"):
        text = str(path)
        if "/src/test/" in text or "/openbank-libs-testing/src/main/" in text:
            files.append(path)
    return files


def referenced_images(root: Path) -> dict[str, list[str]]:
    found: dict[str, list[str]] = {}
    for path in kotlin_files(root):
        text = path.read_text(errors="ignore")
        # Join the split temporal digest literal before matching.
        text = re.sub(r'"\s*\+\s*"', "", text)
        for match in IMAGE_RE.finditer(text):
            image = next(group for group in match.groups() if group)
            if ":" not in image:
                continue
            found.setdefault(image, []).append(str(path.relative_to(root)))
    return found


def check(root: Path, inventory_path: Path) -> int:
    inventory = load_inventory(inventory_path)
    referenced = referenced_images(root)
    missing = sorted(image for image in referenced if image not in inventory)
    print(f"SUBJECTS={len(inventory)}")
    if missing:
        for image in missing:
            print(f"uninventoried Testcontainers image {image} in {referenced[image][0]}")
        return 1
    if len({digest for digest in inventory.values()}) < 1:
        print("inventory is empty")
        return 1
    return 0


def self_test() -> int:
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        inventory = root / "inventory.tsv"
        inventory.write_text(
            "canonical\taliases\tmirror\tupstream\tdigest\n"
            "postgres:18.6-alpine\tdocker.io/library/postgres:18.6-alpine\t"
            "public.ecr.aws/docker/library/postgres\tdocker.io/library/postgres\t"
            + ("a" * 64)
            + "\n"
        )
        src = root / "openbank-demo/src/test/kotlin"
        src.mkdir(parents=True)
        (src / "Ok.kt").write_text('PostgreSQLContainer("postgres:18.6-alpine")\n')
        if check(root, inventory) != 0:
            print("self-test: known image was rejected")
            return 1
        (src / "Bad.kt").write_text('GenericContainer("example/unknown:1")\n')
        if check(root, inventory) == 0:
            print("self-test: unknown image was accepted")
            return 1
        inventory.write_text(
            "canonical\taliases\tmirror\tupstream\tdigest\n"
            "postgres:18.6-alpine\t\tmirror\tupstream\tnot-a-digest\n"
        )
        try:
            load_inventory(inventory)
        except SystemExit:
            print("self-test: malformed digest was rejected")
            return 0
        print("self-test: malformed digest was accepted")
        return 1


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--enforce", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if args.enforce:
        return check(ROOT, INVENTORY)
    parser.error("pass --self-test or --enforce")
    return 2


if __name__ == "__main__":
    sys.exit(main())
