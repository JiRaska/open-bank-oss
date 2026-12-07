#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Plan NEEDS DECISION date-move proposals for ADR-0144 deadlines (amendment 2026-12-02).

WHY. A `target_enforce_date` passing used to redden every PR. On 2026-12-02 it did so
after eight daily @-mentions on #9020 had gone unanswered, and #17896 then moved the
dates by hand. The guard no longer fails a PR that does not touch the rule, so the
forcing function moves here: at T-7 (and for anything already overdue) the horizon
watch opens ONE pull request per (rule, date) that moves the date forward, marked
NEEDS DECISION. The owner merges it, or closes it and graduates the rule instead.

WHAT THIS SCRIPT IS ALLOWED TO DO, AND IT CHECKS ITSELF:
  * it changes exactly ONE line per proposal: that rule's `target_enforce_date` line;
  * it never touches an `enforced:` line, so it can never graduate (or demote) a rule;
  * it never moves a date by more than +30 days (a larger --shift is refused);
  * a rule so overdue that +shift would still land inside the window gets NO proposal:
    it is listed as needing a human, because a proposal that is due again on arrival is
    noise, and moving it further would break the +30 cap.
It only PLANS: writes one rewritten rules.yaml per proposal plus plan.json. The
workflow does the GitHub calls, and never arms or merges anything.

Parsing is not duplicated: candidates come from `check-gate-graduation.sh --findings`,
the same parser the enforcing gate uses, so the two cannot disagree about a rule.

Usage:
  propose-governance-date-move.py --out-dir DIR [--today D] [--window 7] [--shift 30] [--rules PATH]
  propose-governance-date-move.py --self-test
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
GUARD = os.path.join(HERE, "check-gate-graduation.sh")
MAX_SHIFT = 30
DEFAULT_RULES = "openbank-libs/governance/rules.yaml"
BRANCH_PREFIX = "governance/date-move/"


def parse_day(s: str, what: str) -> dt.date:
    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", s or ""):
        raise SystemExit(f"::error::{what} must be YYYY-MM-DD, got {s!r}")
    try:
        return dt.date.fromisoformat(s)
    except ValueError:
        raise SystemExit(f"::error::{what} is not a real date: {s!r}") from None


def findings(rules: str, today: dt.date) -> list[dict]:
    p = subprocess.run(
        ["bash", GUARD, "--findings", "--today", today.isoformat(), rules],
        capture_output=True, text=True,
    )
    if p.returncode != 0:
        # MALFORMED dates land here: fail loud, never guess a date to move.
        sys.stderr.write(p.stdout + p.stderr)
        raise SystemExit(f"::error::check-gate-graduation --findings failed (rc={p.returncode}); refusing to propose anything")
    out = []
    for row in p.stdout.splitlines():
        if not row.strip():
            continue
        name, date, dl, key, end, enf, state = row.split("\t")
        out.append(dict(name=name, date=date, date_line=int(dl), key_line=int(key),
                        end_line=int(end), enforced_line=int(enf), state=state))
    return out


def rewrite(lines: list[str], f: dict, new: str, today: dt.date) -> list[str]:
    idx = f["date_line"] - 1
    old_line = lines[idx]
    m = re.match(r'^(\s*target_enforce_date:\s*)("?)(\d{4}-\d{2}-\d{2})("?)(\s*)(#\s?(.*))?$', old_line.rstrip("\n"))
    if not m or m.group(3) != f["date"]:
        raise SystemExit(f"::error::line {f['date_line']} is not the target_enforce_date {f['date']} of {f['name']}: {old_line!r}")
    prev_reason = (m.group(7) or "").strip()
    note = (f"NEEDS DECISION (auto-proposed {today.isoformat()} by governance-horizon-watch, was {f['date']}): "
            f"graduate to enforce/block, or replace this with a real reason."
            + (f" Previous reason: {prev_reason}" if prev_reason else ""))
    q = m.group(2) or '"'
    new_line = f"{m.group(1)}{q}{new}{q}   # {note}\n"
    out = list(lines)
    out[idx] = new_line
    # Self-check: exactly one line differs, it is this date line, and no `enforced:` changed.
    diff = [i for i, (a, b) in enumerate(zip(lines, out, strict=True)) if a != b]
    assert len(lines) == len(out) and diff == [idx], diff
    assert "enforced:" not in old_line and "enforced:" not in new_line
    return out


def plan(rules: str, today: dt.date, window: int, shift: int, out_dir: str) -> dict:
    if not (1 <= shift <= MAX_SHIFT):
        raise SystemExit(f"::error::--shift must be 1..{MAX_SHIFT} days, got {shift}")
    if window < 0:
        raise SystemExit("::error::--window must be >= 0")
    horizon = today + dt.timedelta(days=window)
    with open(rules, encoding="utf-8") as fh:
        lines = fh.readlines()
    os.makedirs(out_dir, exist_ok=True)
    proposals, needs_human = [], []
    for f in findings(rules, today):
        if f["state"] == "missing":
            continue
        old = dt.date.fromisoformat(f["date"])
        if old > horizon:
            continue
        new = old + dt.timedelta(days=shift)
        if new <= horizon:
            needs_human.append(dict(rule=f["name"], date=f["date"], line=f["date_line"],
                                    reason=f"moving {old.isoformat()} by {shift} days would still leave it inside the {window}-day window"))
            continue
        content = rewrite(lines, f, new.isoformat(), today)
        fname = f"{f['name']}.rules.yaml"
        with open(os.path.join(out_dir, fname), "w", encoding="utf-8") as fh:
            fh.writelines(content)
        proposals.append(dict(
            rule=f["name"], old=f["date"], new=new.isoformat(), line=f["date_line"],
            overdue=f["state"] == "overdue", file=fname,
            branch=f"{BRANCH_PREFIX}{f['name']}-{f['date']}",
            marker=f"<!-- governance-date-move rule={f['name']} date={f['date']} -->",
            title=f"chore(governance): NEEDS DECISION - move {f['name']} target_enforce_date {f['date']} -> {new.isoformat()}",
        ))
    result = dict(today=today.isoformat(), window=window, shift=shift, rules=rules,
                  proposals=proposals, needs_human=needs_human)
    with open(os.path.join(out_dir, "plan.json"), "w", encoding="utf-8") as fh:
        json.dump(result, fh, indent=2)
    return result


def self_test() -> int:
    T = dt.date(2026, 12, 2)
    fails, n = 0, 0

    def case(label: str, ok: bool, detail: str = "") -> None:
        nonlocal fails, n
        n += 1
        if not ok:
            fails += 1
            print(f"::error::self-test: {label} {detail}", file=sys.stderr)

    body = (
        "rules:\n"
        "  due_in_3:\n    enforced: advisory\n    target_enforce_date: \"2026-12-05\"   # producer pending\n"
        "  due_in_30:\n    enforced: advisory\n    target_enforce_date: \"2027-01-01\"\n"
        "  passed:\n    enforced: planned\n    target_enforce_date: \"2026-12-01\"   # review point\n"
        "  long_overdue:\n    enforced: advisory\n    target_enforce_date: \"2026-10-01\"\n"
        "  graduated:\n    enforced: enforce\n    target_enforce_date: \"2026-12-03\"\n"
    )
    with tempfile.TemporaryDirectory() as td:
        rules = os.path.join(td, "rules.yaml")
        with open(rules, "w") as fh:
            fh.write(body)
        out = os.path.join(td, "out")
        r = plan(rules, T, 7, 30, out)
        by = {p["rule"]: p for p in r["proposals"]}
        case("due in 3 days is proposed", "due_in_3" in by, str(r))
        case("due in 30 days is NOT proposed", "due_in_30" not in by, str(r))
        case("already passed is proposed AS OVERDUE", by.get("passed", {}).get("overdue") is True, str(r))
        case("an enforced rule is never proposed", "graduated" not in by, str(r))
        case("overdue past the cap needs a human, no PR",
             [h["rule"] for h in r["needs_human"]] == ["long_overdue"] and "long_overdue" not in by, str(r))
        p = by.get("due_in_3", {})
        case("the move is exactly +30 days", p.get("new") == "2027-01-04", str(p))
        case("one branch per (rule, date)", p.get("branch") == "governance/date-move/due_in_3-2026-12-05", str(p))
        case("the marker names rule and date", p.get("marker") == "<!-- governance-date-move rule=due_in_3 date=2026-12-05 -->", str(p))
        orig = body.splitlines(keepends=True)
        new = open(os.path.join(out, p.get("file", "x")), encoding="utf-8").readlines() if p else []
        changed = [i for i, (a, b) in enumerate(zip(orig, new, strict=False)) if a != b]
        case("exactly one line changes", len(orig) == len(new) and changed == [3], str(changed))
        case("no enforced: line changes", all(orig[i] == new[i] for i, l in enumerate(orig) if "enforced:" in l))
        case("the new line says NEEDS DECISION and keeps the old reason",
             bool(new) and "NEEDS DECISION" in new[3] and "Previous reason: producer pending" in new[3], new[3] if new else "")
        # The rewritten file must still be the same YAML except for that one value.
        try:
            import yaml  # noqa: PLC0415 - optional, CI has it, the check is a bonus
            a, b = yaml.safe_load("".join(orig)), yaml.safe_load("".join(new))
            a["rules"]["due_in_3"]["target_enforce_date"] = "2027-01-04"
            case("YAML is otherwise identical", a == b)
        except ImportError:
            pass
        short = plan(rules, T, 1, 30, os.path.join(td, "short"))
        case("T+3 is outside a 1-day window", "due_in_3" not in {p["rule"] for p in short["proposals"]})
        long = plan(rules, T, 30, 30, os.path.join(td, "long"))
        case("T+30 is inside a 30-day window", "due_in_30" in {p["rule"] for p in long["proposals"]})
        # A shift above the cap is refused.
        try:
            plan(rules, T, 7, 31, out)
            case("--shift 31 is refused", False)
        except SystemExit:
            case("--shift 31 is refused", True)
        # A malformed date fails loud, and plans nothing.
        with open(rules, "w") as fh:
            fh.write("rules:\n  bad:\n    enforced: advisory\n    target_enforce_date: \"2026-02-30\"\n")
        out2 = os.path.join(td, "out2")
        try:
            plan(rules, T, 7, 30, out2)
            case("a malformed date fails loud", False)
        except SystemExit:
            case("a malformed date fails loud", not os.path.exists(os.path.join(out2, "plan.json")))
        # A malformed --today fails loud.
        try:
            parse_day("2026-13-01", "--today")
            case("a malformed --today fails loud", False)
        except SystemExit:
            case("a malformed --today fails loud", True)
    if fails:
        print(f"self-test FAILED ({fails} of {n})", file=sys.stderr)
        return 1
    print(f"self-test ok: date-move proposer ({n} cases, today pinned to {T})")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--rules", default=DEFAULT_RULES)
    ap.add_argument("--today", default=dt.datetime.now(dt.timezone.utc).date().isoformat())
    ap.add_argument("--window", type=int, default=7)
    ap.add_argument("--shift", type=int, default=MAX_SHIFT)
    ap.add_argument("--out-dir")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    if not a.out_dir:
        ap.error("--out-dir is required")
    r = plan(a.rules, parse_day(a.today, "--today"), a.window, a.shift, a.out_dir)
    for p in r["proposals"]:
        print(f"PROPOSE {p['rule']}: {p['old']} -> {p['new']}{' (OVERDUE)' if p['overdue'] else ''}  branch={p['branch']}")
    for h in r["needs_human"]:
        print(f"NEEDS HUMAN {h['rule']}: {h['date']} ({h['reason']})")
    n_adv = sum(1 for _ in findings(a.rules, parse_day(a.today, "--today")))
    print(f"SUBJECTS={n_adv}")
    print(f"{len(r['proposals'])} proposal(s), {len(r['needs_human'])} needing a human, of {n_adv} advisory/planned rule(s) (today {r['today']}, window {r['window']}d).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
