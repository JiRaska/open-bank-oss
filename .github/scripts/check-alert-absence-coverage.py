#!/usr/bin/env python3
"""Absence-coverage ratchet: a paging alert must say what happens when its series DISAPPEAR.

An alert expression evaluated over a metric that stops existing (pod gone, scrape broken,
exporter down, a gauge registered only after its first run) returns an empty vector, and an
empty vector is "no alert" -- indistinguishable from healthy on every dashboard and in
Alertmanager. Only a handful of rules guard against that today, so most critical/warning
alerts go silent exactly when the thing they watch is most broken.

Scope: alert rules (never recording rules) with severity critical or warning in a gitops
PrometheusRule. A rule is COVERED when one of these holds, all decidable from the rule text:

  self       `or absent(m)` / `or absent_over_time(m[..])` over a metric m the rest reads.
  defaulted  every metric it reads is inside a group defaulted by `or vector(...)`.
  covered-by annotation `absence: "covered-by:<AlertName>"`, where <AlertName> is an alert in
             the scan whose expr contains absent(/absent_over_time( AND names at least one
             metric the subject's expr reads. A pointer to an alert that does not watch the
             same series is rejected -- that is the cheap lie this check exists to refuse.
  n/a        annotation `absence: "not-applicable:<reason>"`, reason >= 10 characters. For
             subjects whose disappearance is itself watched elsewhere (e.g. `up` via target
             discovery) or is the healthy state. A declaration, not a proof; review reads it.

Existing gaps are baselined by ALERT NAME in .github/gates/alert-absence-coverage-baseline.yaml,
checked both ways (a new gap fails; a baselined alert now covered, or gone, fails), so the
list only shrinks and a zero-rule scan cannot pass as clean.

  python3 .github/scripts/check-alert-absence-coverage.py --enforce
  python3 .github/scripts/check-alert-absence-coverage.py --write-baseline
  python3 .github/scripts/check-alert-absence-coverage.py --self-test
"""
from __future__ import annotations

import argparse
import pathlib
import re
import sys
import tempfile

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
RULE_GLOB = "openbank-infra/gitops/**/*.yaml"
BASELINE = ROOT / ".github/gates/alert-absence-coverage-baseline.yaml"
SEVERITIES = {"critical", "warning"}
ABSENT = re.compile(r"\babsent(_over_time)?\s*\(")
DEFAULTED = re.compile(r"\bor\s+(on\s*\([^)]*\)\s*)?vector\s*\(")
COVERED_BY = re.compile(r"^covered-by:\s*([A-Za-z_][A-Za-z0-9_]*)\s*$")
NOT_APPLICABLE = re.compile(r"^not-applicable:\s*(\S.{9,})$", re.S)
# Metric names: identifiers followed by `{`, `[`, whitespace/`)`/end, not a function call.
IDENT = re.compile(r"[a-zA-Z_:][a-zA-Z0-9_:]*")
NOT_METRICS = {
    "by", "without", "on", "ignoring", "group_left", "group_right", "and", "or", "unless",
    "bool", "offset", "inf", "nan", "le", "topic", "job", "namespace", "pod", "service",
}


def metrics(expr: str) -> set[str]:
    expr = re.sub(r'"(?:\\.|[^"\\])*"', '""', expr)          # drop label-value strings
    expr = re.sub(r"\{[^}]*\}", "{}", expr)                   # drop matchers
    expr = re.sub(r"\b(by|without|on|ignoring|group_left|group_right)\s*\([^)]*\)", "", expr)
    out = set()
    for m in IDENT.finditer(expr):
        name, rest = m.group(0), expr[m.end():].lstrip()
        if rest.startswith("("):
            continue                                          # function / aggregation
        if name.lower() in NOT_METRICS or re.fullmatch(r"\d.*", name):
            continue
        if re.fullmatch(r"\d+(ms|s|m|h|d|w|y)", name):
            continue
        out.add(name)
    return out


def _close(expr: str, open_idx: int) -> int:
    depth = 0
    for i in range(open_idx, len(expr)):
        depth += {"(": 1, ")": -1}.get(expr[i], 0)
        if depth == 0:
            return i
    return len(expr) - 1


OR_BEFORE = re.compile(r"\bor\s*(on\s*\([^)]*\)\s*)?\(*\s*$")


def self_covered(expr: str) -> bool:
    """absent()/absent_over_time() joined by `or`, over a metric the rest of the expr reads.

    `foo == 0 or absent(unrelated)` and `foo unless absent(foo)` are NOT coverage."""
    spans, watched = [], set()
    for m in ABSENT.finditer(expr):
        end = _close(expr, m.end() - 1)
        prefix = expr[:m.start()]
        if not prefix.strip(" \n\t("):
            return True   # leading absent(): the rule IS an absence alert (any `and` is a gate on it)
        if not OR_BEFORE.search(prefix):
            continue
        spans.append((m.start(), end + 1))
        watched |= metrics(expr[m.end():end])
    if not spans:
        return False
    rest = expr
    for s, e in reversed(spans):
        rest = rest[:s] + rest[e:]
    subject = metrics(rest)
    return bool(watched & subject) or (not subject and bool(watched))


def defaulted(expr: str) -> bool:
    """Every metric the expr reads sits inside a group defaulted by `or vector(...)`.

    `(sum(z) or vector(0)) < 1` is defaulted; `q > 1 and (sum(z) or vector(0)) > 0` is not --
    q can still vanish and empty the whole expression."""
    covered: set[str] = set()
    for m in DEFAULTED.finditer(expr):
        depth, start = 0, 0
        for i in range(m.start() - 1, -1, -1):
            depth += {")": 1, "(": -1}.get(expr[i], 0)
            if depth < 0:
                start = i
                break
        covered |= metrics(expr[start:m.start()])
    subject = metrics(expr)
    return bool(covered) and subject <= covered


def iter_alerts(root: pathlib.Path):
    for f in sorted(root.glob(RULE_GLOB)):
        try:
            docs = list(yaml.safe_load_all(f.read_text()))
        except yaml.YAMLError:
            continue  # yamllint owns syntax
        for doc in docs:
            if not isinstance(doc, dict) or doc.get("kind") != "PrometheusRule":
                continue
            for g in (doc.get("spec") or {}).get("groups") or []:
                for r in g.get("rules") or []:
                    if isinstance(r, dict) and "alert" in r:
                        yield r


def findings(root: pathlib.Path) -> tuple[set[str], list[str], int]:
    """(uncovered alert names, invalid-declaration messages, subjects in scope)."""
    rules = list(iter_alerts(root))
    seen: dict[str, int] = {}
    for r in rules:
        seen[r["alert"]] = seen.get(r["alert"], 0) + 1
    absence_watchers: dict[str, set[str]] = {}
    for r in rules:
        e = str(r.get("expr", ""))
        if self_covered(e):
            absence_watchers.setdefault(r["alert"], set()).update(metrics(e))
    uncovered: set[str] = set()
    invalid: list[str] = []
    n = 0
    for a, k in sorted(seen.items()):
        if k > 1:
            invalid.append(f"{a}: alert name used by {k} rules -- the baseline and covered-by "
                           f"pointers key on the name, so it must be unique")
    for r in rules:
        sev = str((r.get("labels") or {}).get("severity", "")).lower()
        if sev not in SEVERITIES:
            continue
        n += 1
        name, e = r["alert"], str(r.get("expr", ""))
        decl = str((r.get("annotations") or {}).get("absence", "")).strip()
        if decl:
            cb, na = COVERED_BY.match(decl), NOT_APPLICABLE.match(decl)
            if cb:
                target = cb.group(1)
                if target not in absence_watchers:
                    invalid.append(f"{name}: absence covered-by:{target} -- no alert of that name "
                                   f"has an absent()/absent_over_time() expr")
                elif not (absence_watchers[target] & metrics(e)):
                    invalid.append(f"{name}: absence covered-by:{target} -- {target} watches "
                                   f"{sorted(absence_watchers[target])}, none of which "
                                   f"{name} reads ({sorted(metrics(e))})")
                continue
            if na:
                continue
            invalid.append(f"{name}: absence annotation {decl!r} is neither "
                           f"'covered-by:<AlertName>' nor 'not-applicable:<reason >= 10 chars>'")
            continue
        if self_covered(e) or defaulted(e):
            continue
        uncovered.add(name)
    return uncovered, invalid, n


def load_baseline(path: pathlib.Path) -> set[str]:
    if not path.is_file():
        return set()
    return set((yaml.safe_load(path.read_text()) or {}).get("baseline") or [])


def write_baseline(path: pathlib.Path, v: set[str]) -> None:
    head = ("# DERIVED by .github/scripts/check-alert-absence-coverage.py --write-baseline.\n"
            "# Critical/warning alerts that predate the absence-coverage ratchet and fall silent\n"
            "# when their series disappear. Shrink-only: covering one and not removing it here\n"
            "# fails the gate, exactly like adding a new uncovered alert. Burn-down is tracked in\n"
            "# #18145 (critical / money-path first).\n")
    path.write_text(head + yaml.safe_dump({"baseline": sorted(v)}, sort_keys=True))


def check(root: pathlib.Path, baseline: pathlib.Path) -> int:
    v, invalid, n = findings(root)
    b = load_baseline(baseline)
    new, stale = sorted(v - b), sorted(b - v)
    print(f"SUBJECTS={n}")
    print(f"alert-absence-coverage: {n} critical/warning alerts, {len(v)} uncovered, "
          f"{len(b)} baselined, {len(invalid)} invalid declarations")
    for a in new:
        print(f"::error::alert {a} goes silent if its series disappear: add an absent() rule, "
              f"or annotation absence: \"covered-by:<AlertName>\" / \"not-applicable:<reason>\"")
    for a in stale:
        print(f"::error::baseline entry {a} is now covered (or gone) -- remove it: "
              f"python3 .github/scripts/check-alert-absence-coverage.py --write-baseline")
    for m in invalid:
        print(f"::error::{m}")
    if n == 0:
        print("::error::scanned 0 critical/warning alerts -- the glob found nothing")
        return 1
    return 1 if (new or stale or invalid) else 0


def self_test() -> int:
    def rule(name, expr, sev="critical", absence=None):
        ann = f"\n          annotations: {{absence: {absence!r}}}" if absence else ""
        return (f"        - alert: {name}\n          expr: {expr!r}\n"
                f"          labels: {{severity: {sev}}}{ann}\n")
    head = "kind: PrometheusRule\nspec:\n  groups:\n    - name: g\n      rules:\n"
    good = head + "".join([
        rule("Watcher", "absent(kafka_topic_partition_current_offset)"),
        rule("SelfCovered", "foo_up == 0 or absent(foo_up)"),
        rule("GatedAbsence", 'absent(gauge_x) and on() count(up{namespace="n"} == 1) > 0'),
        rule("Defaulted", "(sum(rate(bar_total[5m])) or vector(0)) < 1"),
        rule("Pointed", 'sum by (topic) (kafka_topic_partition_current_offset{topic="x"}) > 0',
             absence="covered-by:Watcher"),
        rule("Declared", "up == 0", absence="not-applicable:target discovery alerts on vanished targets"),
        rule("Info", "baz > 1", sev="info"),
        "        - record: job:baz:sum\n          expr: sum(baz)\n",
    ])
    bad = head + "".join([
        rule("Silent", "payments_pending > 10"),
        rule("WrongPointer", "ledger_lag_seconds > 60", absence="covered-by:Watcher"),
        rule("DanglingPointer", "x_total > 0", sev="warning", absence="covered-by:NoSuchAlert"),
        rule("LazyNA", "y > 0", absence="not-applicable:n/a"),
        rule("AbsentUnrelated", "foo_up == 0 or absent(other_metric)"),
        rule("UnlessAbsent", "foo_up == 0 unless absent(foo_up)"),
        rule("DefaultUnrelated", "sum(rate(q_total[5m])) < 1 and (sum(z) or vector(0)) > 0"),
    ])
    dup = head + rule("Watcher", "absent(kafka_topic_partition_current_offset)", sev="warning")
    fails = 0
    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)
        p = root / "openbank-infra/gitops/c"
        p.mkdir(parents=True)
        (p / "good.yaml").write_text(good)
        base = root / "b.yaml"
        if check(root, base) != 0:
            print("FAIL: covered rules rejected"); fails += 1
        (p / "bad.yaml").write_text(bad)
        v, invalid, _ = findings(root)
        if v != {"Silent", "AbsentUnrelated", "UnlessAbsent", "DefaultUnrelated"}:
            print(f"FAIL: uncovered {sorted(v)}"); fails += 1
        if {m.split(":")[0] for m in invalid} != {"WrongPointer", "DanglingPointer", "LazyNA"}:
            print(f"FAIL: invalid declarations {invalid}"); fails += 1
        if check(root, base) != 1:
            print("FAIL: an uncovered alert was accepted"); fails += 1
        (p / "bad.yaml").write_text(dup)
        _, invalid, _ = findings(root)
        if not any(m.startswith("Watcher: alert name used by 2") for m in invalid):
            print(f"FAIL: duplicate alert name not reported: {invalid}"); fails += 1
        (p / "bad.yaml").write_text(head + rule("Silent", "payments_pending > 10"))
        write_baseline(base, {"Silent"})
        if check(root, base) != 0:
            print("FAIL: baselined alert rejected"); fails += 1
        (p / "bad.yaml").unlink()
        if check(root, base) != 1:
            print("FAIL: stale baseline accepted"); fails += 1
        empty = root / "empty"
        empty.mkdir()
        if check(empty, base) != 1:
            print("FAIL: a scan of zero rules passed"); fails += 1
    print("self-test:", "FAIL" if fails else "ok")
    return 1 if fails else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--enforce", action="store_true")
    g.add_argument("--write-baseline", action="store_true")
    g.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    if a.write_baseline:
        v, invalid, n = findings(ROOT)
        write_baseline(BASELINE, v)
        print(f"wrote {len(v)} baseline entries over {n} alerts ({len(invalid)} invalid declarations)")
        return 0
    return check(ROOT, BASELINE)


if __name__ == "__main__":
    sys.exit(main())
