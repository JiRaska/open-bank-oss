#!/usr/bin/env python3
"""Initialize the release marker for a new JVM component.

Release Please owns all subsequent version changes. Registry autoheal derives the
shared registries after merge; the feature branch need not edit them. Run in an isolated
checkout whose existing markers and registries agree.
"""
from __future__ import annotations

import argparse
import os
import pathlib
import re
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
INITIAL_VERSION = "0.1.0\n"
NAME = re.compile(r"openbank-[a-z][a-z0-9]*(?:-[a-z0-9]+)*\Z")
# ADR-0029 D2 keeps shared libraries off the release train; ADR-0319 versions generated
# clients by the provider API contract; ADR-0100 marks openbank-simulation as tooling.
# Presence of version.txt is what later enrolls a module, so bootstrap must refuse these
# families even when they currently have no marker.
UNRELEASED_PREFIXES = ("openbank-libs", "openbank-client-")
UNRELEASED_NAMES = frozenset({"openbank-simulation"})


def is_unenrolled(name: str) -> bool:
    return name in UNRELEASED_NAMES or name.startswith(UNRELEASED_PREFIXES)


def bootstrap(name: str) -> None:
    if not NAME.fullmatch(name):
        raise ValueError("component must be an openbank-* directory name")
    if is_unenrolled(name):
        raise ValueError(
            "component is not enrolled on the release train "
            "(ADR-0029 / ADR-0100 / ADR-0319 keep libraries, generated clients, and simulation unreleased)"
        )
    component = ROOT / name
    if component.is_symlink() or not component.is_dir() or not (component / "build.gradle.kts").is_file():
        raise ValueError("component must be an existing, non-symlink JVM service directory")
    marker = component / "version.txt"
    if marker.exists() or marker.is_symlink():
        raise ValueError("version.txt already exists; existing versions are owned by Release Please")
    generator = ROOT / ".github/scripts/gen-release-registry.py"
    subprocess.run([sys.executable, str(generator), "--check"], cwd=ROOT, check=True)
    # Write a complete marker before linking it into place. link() refuses an existing
    # target even if another process creates it after the check above.
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=component, delete=False) as out:
            temporary = pathlib.Path(out.name)
            out.write(INITIAL_VERSION)
            out.flush()
            os.fchmod(out.fileno(), 0o644)
            os.fsync(out.fileno())
        os.link(temporary, marker)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)



def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("component")
    args = parser.parse_args()
    try:
        bootstrap(args.component)
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        print(f"bootstrap failed: {exc}", file=sys.stderr)
        return 1
    print(f"Initialized {args.component} at 0.1.0; review and commit the marker; registry autoheal runs after merge.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
