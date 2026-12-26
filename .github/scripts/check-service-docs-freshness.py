#!/usr/bin/env python3
"""Require authored docs to accompany production changes in runnable services.

Generated build facts cover versions and provenance. They cannot explain a new
business rule, endpoint, or operation. This PR gate makes that editorial step
visible for every service, including newly added modules.
"""

import argparse
from pathlib import Path
import re
import subprocess
import sys


def changed_paths(repo: Path, base: str, head: str) -> dict[str, str]:
    result = subprocess.run(
        ["git", "diff", "--name-status", "-z", "--no-renames", "--diff-filter=ACDM", f"{base}...{head}", "--"],
        cwd=repo,
        check=True,
        capture_output=True,
        text=True,
    )
    entries = result.stdout.rstrip("\0").split("\0") if result.stdout else []
    return {path: status for status, path in zip(entries[::2], entries[1::2], strict=True)}


def authored_docs_at_head(repo: Path, head: str) -> set[str]:
    result = subprocess.run(
        ["git", "ls-tree", "-r", "-l", "-z", head, "--"],
        cwd=repo,
        check=True,
        capture_output=True,
        text=True,
    )
    docs = set()
    for entry in result.stdout.split("\0"):
        if not entry:
            continue
        metadata, path = entry.split("\t", 1)
        if path.endswith(".md") and int(metadata.rsplit(" ", 1)[-1]) > 0:
            docs.add(path)
    return docs


def build_files_at_head(repo: Path, head: str) -> dict[str, str]:
    """Map each top-level openbank-* directory to its build.gradle.kts content at the PR head."""
    listing = subprocess.run(
        ["git", "ls-tree", "-d", "--name-only", "-z", head, "--"],
        cwd=repo,
        check=True,
        capture_output=True,
        text=True,
    )
    directories = [name for name in listing.stdout.split("\0") if name.startswith("openbank-")]
    # One batch process: a git process per module made this gate take over ten seconds.
    output = subprocess.run(
        ["git", "cat-file", "--batch"],
        cwd=repo,
        check=True,
        capture_output=True,
        input="".join(f"{head}:{name}/build.gradle.kts\n" for name in directories).encode(),
    ).stdout
    builds = {}
    offset = 0
    for name in directories:
        end = output.index(b"\n", offset)
        header = output[offset:end]
        offset = end + 1
        if header.endswith(b" missing"):
            continue
        size = int(header.rsplit(b" ", 1)[-1])
        builds[name] = output[offset:offset + size].decode()
        offset += size + 1
    return builds


def runnable_services_at_head(repo: Path, head: str) -> list[str]:
    # Read modules from the same commit as their docs. The checkout is the synthetic merge with
    # current main, so it also holds services that landed after this PR was cut.
    return sorted(
        module
        for module, build in build_files_at_head(repo, head).items()
        if re.search(r'^\s*(?:plugins\s*\{\s*)?id\(["\']openbank\.quarkus-service["\']\)', build, re.MULTILINE)
        and ('project(":openbank-libs-runtime")' in build or 'project(":openbank-libs")' in build)
    )


def missing_updates(modules: list[str], paths: dict[str, str], head_files: set[str]) -> list[str]:
    failures = []
    for module in modules:
        prefix = f"{module}/"
        code_changed = any(
            p == f"{module}/build.gradle.kts"
            or (p.startswith(f"{prefix}src/main/") and not p.startswith(f"{prefix}src/main/resources/docs/"))
            for p in paths
        )
        docs_changed = any(
            p.startswith(f"{prefix}src/main/resources/docs/") and p.endswith(".md") and status in ("A", "M")
            for p, status in paths.items()
        )
        if code_changed and not docs_changed:
            failures.append(module)
        elif not any(
            path.startswith(f"{prefix}src/main/resources/docs/") and path.endswith(".md")
            for path in head_files
        ):
            failures.append(module)
    # openbank-libs-testing is deliberately absent: it is a test-fixture library that is only ever a
    # testImplementation dependency ("never a runtime dependency", openbank-libs/docs/README.en.md), so
    # a change there cannot alter anything a deployed service does and has nothing to document.
    shared_sources = (
        "openbank-libs/", "openbank-libs-domain/", "openbank-libs-runtime/",
        "openbank-libs-lending/", "openbank-libs-iso20022/",
    )
    shared_changed = any(
        p.startswith(f"{prefix}src/main/") or p == f"{prefix}build.gradle.kts"
        for prefix in shared_sources for p in paths
    )
    if shared_changed and not any(
        p.startswith("openbank-libs/docs/") and p.endswith(".md") and status in ("A", "M")
        for p, status in paths.items()
    ):
        failures.append("openbank-libs")
    return failures


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", required=True, help="PR base commit or ref")
    parser.add_argument("--head", required=True, help="Actual PR head commit, never the synthetic merge commit")
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[2]
    try:
        failures = missing_updates(
            runnable_services_at_head(repo, args.head),
            changed_paths(repo, args.base, args.head),
            authored_docs_at_head(repo, args.head),
        )
    except subprocess.CalledProcessError as exc:
        print(f"Cannot compare service documentation with {args.base}: {exc}", file=sys.stderr)
        return 2
    if failures:
        for module in failures:
            docs = "openbank-libs/docs/*.md" if module == "openbank-libs" else f"{module}/src/main/resources/docs/*.md"
            print(f"{module}: missing authored documentation or production inputs changed without {docs}", file=sys.stderr)
        return 1
    print("Service documentation accompanies all changed production modules.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
