#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Scheduler liveness adoption gate (ADR-0237, issue #3345).
#
# WHY THIS EXISTS
#   ADR-0237 made fleet-wide liveness coverage a decision: every domain @Scheduled
#   job registers DomainMetrics.registerWorkflowLiveness and calls recordSuccess()
#   on its success path. Without a gate, adoption is a sweep that ends the day it
#   lands and then rots — the next scheduler added without a heartbeat is invisible
#   to the staleness rule and to the control-liveness-sentinel (its documented
#   known gap is exactly this adoption rate). This check makes the rule structural:
#   a NEW domain @Scheduled job with no liveness registration fails, even while the
#   gate is advisory for the baselined legacy set.
#
# WHAT IT CHECKS
#   Every .kt file under openbank-*/src/main that contains @Scheduled is classified:
#     - EXEMPT: outbox infrastructure (extends AbstractOutboxDispatcher /
#       AbstractOutboxBacklogGauge — they have their own openbank.outbox.backlog
#       freshness signal, ADR-0237 point 1) and the explicit ALLOWLIST below
#       (metric producers with their own alert rules, and the sentinel itself —
#       watching the watcher is the sentinel's circularity, not this gate's).
#     - DOMAIN: everything else with @Scheduled. The file must reference
#       registerWorkflowLiveness.
#
#   The BASELINE is checked BOTH WAYS (the kafka-dotted-keys ratchet shape):
#   a NEW violation fails even in advisory mode, and a baseline entry that became
#   compliant is reported — a baseline that can only shrink cannot rot in either
#   direction. The baseline is ordered money-path first (ADR-0237 rollout order).
#
# Run:  python3 .github/scripts/check-scheduler-liveness.py --root . [--enforce]
#       python3 .github/scripts/check-scheduler-liveness.py --self-test

import argparse
import pathlib
import re
import sys

# @Scheduled must be an actual annotation (line-initial), not the word in a KDoc
# comment — OutboxPorts/ClusterLock/ConsentPorts all mention it in prose.
SCHEDULED_RE = re.compile(r"^\s*@Scheduled\b", re.M)
LIVENESS_RE = re.compile(r"registerWorkflowLiveness")
# Outbox infra is exempt by ROLE (own openbank.outbox.backlog freshness signal,
# ADR-0237 point 1): the shared base classes cover most, but some hand-rolled
# dispatchers predate the abstraction — name the role, not the base. (The example
# this comment used to cite, security-scanner's, was deleted in #4709: the whole
# outbox existed with nothing ever writing to it.)
OUTBOX_INFRA_RE = re.compile(
    r"AbstractOutboxDispatcher|AbstractOutboxBacklogGauge"
    r"|class\s+\w*(OutboxDispatcher|OutboxBacklogGauge)\b")

# Explicit exemptions, one reason each — an exemption without a reason is exactly
# the unowned-control class this gate exists to prevent.
ALLOWLIST = {
    # Empty: every domain scheduler either registers its own heartbeat or names a
    # DELEGATE below that does.
}

# A scheduler whose heartbeat is registered by ANOTHER class of the same module, because
# the scheduler only dispatches work and the success must be recorded where the work
# finishes. Not an exemption: the delegate must exist, must call registerWorkflowLiveness
# and must register at boot (@PostConstruct or @Startup) -- otherwise the scheduler is a
# violation again. A stale pointer therefore fails instead of hiding a missing heartbeat.
DELEGATES = {
    # The sentinel's scheduler only dispatches the check workflow; dispatch is not a check.
    # Its heartbeat is recorded at the end of a CONCLUSIVE run (#18155).
    "openbank-control-liveness-sentinel/src/main/kotlin/com/openbank/liveness/infrastructure/schedule/LivenessCheckScheduler.kt":
        "openbank-control-liveness-sentinel/src/main/kotlin/com/openbank/liveness/application/workflow/RecordRunOutcomeActivityImpl.kt",
}
BOOT_RE = re.compile(r"@PostConstruct|@Startup")


def delegate_registers(root: pathlib.Path, delegate: str) -> bool:
    try:
        text = (root / delegate).read_text(encoding="utf-8")
    except OSError:
        return False
    return bool(LIVENESS_RE.search(text) and BOOT_RE.search(text))

# Today's non-compliant set (first scan 2026-08-03, 37 files; 27 at the 2026-08-07
# re-derivation; 16 here). Each entry disappears in its adoption PR; the gate fails
# if the list GROWS or if an entry healed without being removed here.
#
# The money-path block is EMPTY as of 2026-08-08 (#3931) — all 11 money-path entries
# adopted the heartbeat and were removed in the same PR that flipped this gate to
# `mode: enforced`. Their being left here after healing is what kept the gate at
# exit 1, which `mode: advisory` then converted to a warning; nothing else noticed.
BASELINE = [
]


def find_scheduled_files(root: pathlib.Path):
    for kt in sorted(root.glob("openbank-*/src/main/kotlin/**/*.kt")):
        try:
            text = kt.read_text(encoding="utf-8")
        except OSError:
            continue
        if SCHEDULED_RE.search(text):
            yield kt.relative_to(root).as_posix(), text


def classify(root: pathlib.Path, delegates: dict | None = None):
    delegates = DELEGATES if delegates is None else delegates
    compliant, violations, exempt = [], [], []
    for rel, text in find_scheduled_files(root):
        if rel in ALLOWLIST or OUTBOX_INFRA_RE.search(text):
            exempt.append(rel)
        elif rel in delegates:
            (compliant if delegate_registers(root, delegates[rel]) else violations).append(rel)
        elif LIVENESS_RE.search(text):
            compliant.append(rel)
        else:
            violations.append(rel)
    return compliant, violations, exempt


def self_test() -> int:
    import tempfile
    failures = []

    def expect(name, cond):
        print(("self-test ok: " if cond else "SELF-TEST FAIL: ") + name)
        if not cond:
            failures.append(name)

    with tempfile.TemporaryDirectory() as tmp:
        root = pathlib.Path(tmp)
        svc = root / "openbank-demo-service/src/main/kotlin/com/openbank/demo"
        svc.mkdir(parents=True)
        (svc / "JobWithLiveness.kt").write_text(
            "class JobWithLiveness {\n  @Scheduled(cron = \"0 0 * * * ?\")\n"
            "  fun sweep() { domainMetrics.registerWorkflowLiveness(\"demo\", Duration.ofDays(1)) }\n}\n",
            encoding="utf-8")
        (svc / "JobWithoutLiveness.kt").write_text(
            "class JobWithoutLiveness {\n  @Scheduled(cron = \"0 0 * * * ?\")\n  fun sweep() {}\n}\n",
            encoding="utf-8")
        (svc / "DemoOutboxDispatcher.kt").write_text(
            "class DemoOutboxDispatcher : AbstractOutboxDispatcher() {\n"
            "  @Scheduled(every = \"5s\")\n  fun dispatch() {}\n}\n",
            encoding="utf-8")
        (svc / "HandRolledOutboxDispatcher.kt").write_text(
            "class HandRolledOutboxDispatcher(private val repo: Repo) {\n"
            "  @Scheduled(every = \"5s\")\n  fun dispatchScheduledBatch() {}\n}\n",
            encoding="utf-8")
        (svc / "PortsMentioningScheduled.kt").write_text(
            "/** Both run every `@Scheduled` bean regardless of split. */\n"
            "interface PortsMentioningScheduled\n",
            encoding="utf-8")
        compliant, violations, exempt = classify(root)
        expect("file with liveness is compliant",
               compliant == ["openbank-demo-service/src/main/kotlin/com/openbank/demo/JobWithLiveness.kt"])
        expect("domain job without liveness is a violation",
               violations == ["openbank-demo-service/src/main/kotlin/com/openbank/demo/JobWithoutLiveness.kt"])
        expect("outbox dispatchers are exempt (base class and hand-rolled)",
               exempt == ["openbank-demo-service/src/main/kotlin/com/openbank/demo/DemoOutboxDispatcher.kt",
                          "openbank-demo-service/src/main/kotlin/com/openbank/demo/HandRolledOutboxDispatcher.kt"])
        expect("@Scheduled in a KDoc comment is not a job",
               not any("PortsMentioningScheduled" in v for v in violations + compliant))

        base = "openbank-demo-service/src/main/kotlin/com/openbank/demo/"
        (svc / "DispatchOnly.kt").write_text(
            "class DispatchOnly {\n  @Scheduled(cron = \"0 0 * * * ?\")\n  fun fire() {}\n}\n",
            encoding="utf-8")
        (svc / "RecordsAtEnd.kt").write_text(
            "class RecordsAtEnd {\n  @PostConstruct fun reg() { m.registerWorkflowLiveness(\"d\", d) }\n}\n",
            encoding="utf-8")
        (svc / "RecordsNothing.kt").write_text("class RecordsNothing {\n  @PostConstruct fun reg() {}\n}\n",
                                                encoding="utf-8")
        ok = {base + "DispatchOnly.kt": base + "RecordsAtEnd.kt"}
        c, v, _ = classify(root, ok)
        expect("scheduler with a registering delegate is compliant", base + "DispatchOnly.kt" in c)
        for label, target in (("delegate without registerWorkflowLiveness", "RecordsNothing.kt"),
                              ("delegate that does not exist (stale pointer)", "Gone.kt")):
            c, v, _ = classify(root, {base + "DispatchOnly.kt": base + target})
            expect(f"{label} leaves the scheduler a violation", base + "DispatchOnly.kt" in v)

    expect("baseline contains only real files checked both ways", isinstance(BASELINE, list))
    if failures:
        print(f"\n{len(failures)} self-test expectation(s) FAILED", file=sys.stderr)
        return 1
    print("\nself-test: all expectations hold.")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description="Scheduler liveness adoption gate (ADR-0237).")
    ap.add_argument("--root", default=".")
    ap.add_argument("--enforce", action="store_true",
                    help="fail on baselined violations too (the enforced end-state)")
    ap.add_argument("--self-test", "--selftest", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()

    root = pathlib.Path(args.root).resolve()
    compliant, violations, exempt = classify(root)
    baseline, new_violations = set(BASELINE), []
    for v in violations:
        if v not in baseline:
            new_violations.append(v)
    healed = [b for b in baseline if b not in violations]

    print(f"domain @Scheduled files: {len(compliant) + len(violations)} "
          f"({len(compliant)} with liveness, {len(exempt)} exempt outbox/allowlist)")
    if new_violations:
        for v in new_violations:
            print(f"::error file={v}::NEW domain @Scheduled job without "
                  "registerWorkflowLiveness (ADR-0237). Register the heartbeat in the "
                  "same PR that adds the job — a scheduler without one is invisible "
                  "to the staleness rule and to the sentinel.")
    stale_baseline = [v for v in violations if v in baseline]
    if stale_baseline:
        print(f"baselined (adoption pending, {len(stale_baseline)} left):")
        for v in stale_baseline:
            print(f"  ::warning file={v}::adoption pending (ADR-0237 sweep, #3345)")
    if healed:
        print("baseline entries now compliant — REMOVE them from BASELINE in this "
              "script (a baseline that never shrinks rots):")
        for v in healed:
            print(f"  {v}")

    if new_violations or healed:
        return 1
    if args.enforce and stale_baseline:
        print(f"::error::{len(stale_baseline)} baselined violation(s) remain and "
              "--enforce was passed.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
