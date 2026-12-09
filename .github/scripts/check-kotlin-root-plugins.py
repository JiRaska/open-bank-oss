#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Keep the Kotlin Gradle plugin on one root-owned classloader.

Kotlin 2.5 fails checkKotlinGradlePluginConfigurationErrors when subprojects
load KGP independently. Declaring both Kotlin plugins with `apply false` in the
root build gives every subproject the same plugin classloader without applying
Kotlin to the root project itself.
"""

import argparse
import re
from pathlib import Path


PLUGIN_ALIASES = ("kotlin.jvm", "kotlin.allopen")


def problems(build_script: str) -> list[str]:
    failures = []
    for alias in PLUGIN_ALIASES:
        declaration = re.escape(f"alias(libs.plugins.{alias})")
        if not re.search(rf"^\s*{declaration}\s+apply\s+false\s*$", build_script, re.MULTILINE):
            failures.append(f"root build.gradle.kts must declare alias(libs.plugins.{alias}) apply false")
    return failures


def self_test() -> None:
    valid = """plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.allopen) apply false
}
"""
    assert problems(valid) == []

    for alias in PLUGIN_ALIASES:
        missing = "\n".join(
            line for line in valid.splitlines() if f"libs.plugins.{alias}" not in line
        )
        assert any(alias in problem for problem in problems(missing))

    applied = valid.replace(" apply false", "")
    assert len(problems(applied)) == len(PLUGIN_ALIASES)
    print("check-kotlin-root-plugins: self-test OK")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return 0

    failures = problems((args.root / "build.gradle.kts").read_text(encoding="utf-8"))
    print(f"SUBJECTS={len(PLUGIN_ALIASES)}")
    for failure in failures:
        print(f"::error file=build.gradle.kts::{failure}")
    if failures:
        return 1
    print("OK: Kotlin plugins share the root-owned plugin classloader.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
