#!/usr/bin/env python3
"""Ratchet production Kotlin uses of the legacy workflow liveness API (#17840)."""

from __future__ import annotations

import argparse
import re
import runpy
import subprocess
from collections import Counter, defaultdict
from pathlib import Path

BASELINE = Path(".github/scripts/workflow-bare-success-baseline.txt")
SCRIPTS = Path(__file__).resolve().parent
strip_kotlin_noise = runpy.run_path(str(SCRIPTS / "check-domain-purity.py"))["strip_kotlin_noise"]

# The recorder owns this name in production Kotlin. Match the method spelling so
# inferred receivers, safe calls and implicit receivers are covered without a compiler.
IDENTIFIER = r"(?:\w+|`[^\n`]+`)"
METHOD = r"(?:\brecordSuccess\b|`recordSuccess`)"
USES = re.compile(
    rf"(?:(?P<receiver>{IDENTIFIER})\s*(?:\?\.|\.|!!\s*\.)\s*)?{METHOD}\s*\(\s*\)"
    rf"|(?:(?P<reference>{IDENTIFIER})\s*)?::\s*{METHOD}"
)


def occurrences(source: str) -> dict[str, list[int]]:
    locations: dict[str, list[int]] = defaultdict(list)
    for match in USES.finditer(strip_kotlin_noise(source)):
        receiver = match["receiver"] or match["reference"] or "<implicit or expression>"
        locations[receiver].append(source.count("\n", 0, match.start()) + 1)
    return locations


def scan(root: Path) -> tuple[dict[tuple[str, str], list[int]], int]:
    findings = {}
    subjects = 0
    for path in sorted(root.glob("openbank-*/src/main/**/*.kt")):
        relative = path.relative_to(root)
        if relative.parts[0] == "openbank-libs-runtime":
            continue
        subjects += 1
        source = path.read_text(encoding="utf-8")
        if "recordSuccess" in source:
            for receiver, lines in occurrences(source).items():
                findings[relative.as_posix(), receiver] = lines
    return findings, subjects


def parse_baseline(source: str) -> Counter[tuple[str, str]]:
    counts: Counter[tuple[str, str]] = Counter()
    for number, line in enumerate(source.splitlines(), start=1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        path, receiver, count = line.rsplit("|", 2)
        key = (path, receiver)
        if not path or not receiver or not count.isdecimal() or int(count) < 1 or key in counts:
            raise ValueError(f"{BASELINE}:{number}: expected a unique path|receiver|positive count")
        counts[key] = int(count)
    return counts


def baseline_at(root: Path, ref: str) -> Counter[tuple[str, str]] | None:
    def read_git(*args: str) -> str:
        return subprocess.check_output(["git", "-C", str(root), *args], text=True)

    commit = read_git("rev-parse", "--verify", "--end-of-options", f"{ref}^{{commit}}").strip()
    if not read_git("ls-tree", commit, "--", BASELINE.as_posix()):
        return None  # The PR introducing this gate establishes the baseline.
    return parse_baseline(read_git("show", f"{commit}:{BASELINE.as_posix()}"))


def violations(findings, baseline, previous=None) -> list[str]:
    errors = []
    actual = Counter({key: len(lines) for key, lines in findings.items()})
    for (path, receiver), excess in sorted((actual - baseline).items()):
        lines = ", ".join(str(line) for line in findings[path, receiver])
        errors.append(
            f"{path} (lines {lines}): {receiver} has {excess} new bare recordSuccess use(s). "
            "Record an explicit workflow outcome instead."
        )
    for (path, receiver), stale in sorted((baseline - actual).items()):
        errors.append(f"{BASELINE}: {path}|{receiver} has {stale} stale baseline use(s). Reduce or remove the entry.")
    if previous is not None:
        for (path, receiver), growth in sorted((baseline - previous).items()):
            errors.append(f"{BASELINE}: baseline grew by {growth} for {path}|{receiver}.")
    return errors


def self_test() -> None:
    source = """// liveness.recordSuccess()
/* outer /* nested */ liveness.recordSuccess() */
val message = "liveness.recordSuccess()"
val raw = \"\"\"liveness.recordSuccess()\"\"\"
live?.recordSuccess(/* why */)
live
    !!.recordSuccess(
)
with(live) { recordSuccess() }
val saved = live::recordSuccess
other.recordSuccess(true)
live.recordRun(outcome)
"""
    assert occurrences(source) == {"live": [5, 6, 10], "<implicit or expression>": [9]}
    key = ("test.kt", "live")
    findings = {key: [5, 6]}
    assert not violations(findings, Counter({key: 2}))
    assert "new bare recordSuccess" in violations(findings, Counter({key: 1}))[0]
    assert "stale baseline" in violations(findings, Counter({key: 3}))[0]
    assert "baseline grew" in violations(findings, Counter({key: 2}), Counter({key: 1}))[0]
    assert parse_baseline("# comment\ntest.kt|live|2\n") == Counter({key: 2})
    print("workflow-bare-success self-test passed")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path("."))
    parser.add_argument("--base", default="")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
        return 0
    try:
        baseline = parse_baseline((args.root / BASELINE).read_text(encoding="utf-8"))
        previous = baseline_at(args.root, args.base) if args.base else None
        findings, subjects = scan(args.root)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"workflow-bare-success gate could not run: {error}")
        return 2
    print(f"SUBJECTS={subjects}")
    errors = violations(findings, baseline, previous)
    if errors:
        print("\n".join(errors))
        return 1
    print(f"workflow-bare-success: {sum(baseline.values())} existing uses; none added")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
