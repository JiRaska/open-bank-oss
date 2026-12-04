#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Report every dated field a gate turns red on expiry that lands within the horizon.

WHY (2026-12-04). `.github/config-inventory.yaml` `github.unprovisioned[3]` carried
`review_by: 2026-12-03`. `check-config-inventory.py` compares it against today, so at
00:00Z on 2026-12-04 `main` and every open PR went red (fixed by #18135). The date had
been in the tree since 2026-11-19 (#16835), and `governance-horizon-watch` ran daily the
whole time and reported nothing -- because its scan was a HAND-KEPT list of three
warners (`check-gate-graduation.sh`, `validate-flags.py`, `check-readiness-attestations.py`)
and `review_by` in config-inventory was in none of them. The date-move proposer in #17994
had the same shape one level down: it only reads `target_enforce_date` in rules.yaml.

WHAT THIS DOES INSTEAD. The field set is DERIVED from the gates, never listed:
  1. walk `.github/scripts/check-*.py`; parse each with `ast`;
  2. find every comparison (`<`, `<=`, `>`, `>=`) where one side mentions a name bound
     to the current date (`today`, `now`, or anything assigned from `date.today()`,
     `datetime.now()`/`utcnow()`, a `today_utc()`-style helper, or `--today`);
  3. trace the OTHER side back through assignments in the same function and collect
     the string keys it was read with (`x.get("key")`, `x["key"]`);
  4. scan every tracked YAML/JSON file for `key: YYYY-MM-DD` with a derived key, and
     report each date that is already past or within `--warn-days`.
So a new gate that starts comparing a new field against today is covered the day it
merges, with no edit here. `--list-fields` prints the derivation, script by script.

It only REPORTS and always exits 0 in scan mode (a warner must never be red; see
governance-horizon-watch.yml). `--self-test` is the load-bearing half and exits 1 on
failure: it plants a config-inventory `review_by` two days out and asserts this finds
it, and asserts the pre-2026-12-04 field set (`target_enforce_date` only) does NOT --
the negative case that shows the old behaviour missed exactly this.

Usage:
  scan-date-bomb-horizon.py [--root .] [--today YYYY-MM-DD] [--warn-days 30]
  scan-date-bomb-horizon.py --list-fields [--root .]
  scan-date-bomb-horizon.py --self-test
"""
from __future__ import annotations

import argparse
import ast
import datetime as dt
import re
import subprocess
import sys
import tempfile
from pathlib import Path

CMP = (ast.Lt, ast.LtE, ast.Gt, ast.GtE)
NOW_NAMES = {"today", "now"}
NOW_CALL_ATTRS = {"today", "now", "utcnow"}
# The shell gate is not Python; its one field is read by its own `--findings` parser and
# already has a horizon lane. Kept here only so the self-test can model the OLD scope.
LEGACY_FIELDS = {"target_enforce_date"}
DATE_LINE = re.compile(
    r"""^\s*(?:-\s+)?["']?(?P<key>[A-Za-z_][A-Za-z0-9_\-]*)["']?\s*:\s*["']?(?P<date>\d{4}-\d{2}-\d{2})(?![\d:T])"""
)


def _strings_read(node: ast.AST) -> set[str]:
    """String keys an expression reads with `.get("k")` or `["k"]`."""
    out: set[str] = set()
    for n in ast.walk(node):
        if isinstance(n, ast.Subscript) and isinstance(n.slice, ast.Constant) and isinstance(n.slice.value, str):
            out.add(n.slice.value)
        elif (isinstance(n, ast.Call) and isinstance(n.func, ast.Attribute) and n.func.attr == "get"
              and n.args and isinstance(n.args[0], ast.Constant) and isinstance(n.args[0].value, str)):
            out.add(n.args[0].value)
    return out


def _names(node: ast.AST) -> set[str]:
    return {n.id for n in ast.walk(node) if isinstance(n, ast.Name)}


def _is_now_expr(node: ast.AST, now_names: set[str]) -> bool:
    for n in ast.walk(node):
        if isinstance(n, ast.Name) and n.id in now_names:
            return True
        if isinstance(n, ast.Call):
            f = n.func
            if isinstance(f, ast.Attribute) and f.attr in NOW_CALL_ATTRS:
                return True
            if isinstance(f, ast.Name) and f.id.startswith("today"):
                return True
    return False


def _assignments(fn: ast.AST) -> dict[str, list[ast.AST]]:
    out: dict[str, list[ast.AST]] = {}
    for n in ast.walk(fn):
        if isinstance(n, (ast.Assign, ast.AnnAssign, ast.NamedExpr)) and getattr(n, "value", None) is not None:
            targets = n.targets if isinstance(n, ast.Assign) else [n.target]
            for t in targets:
                for name in _names(t):
                    out.setdefault(name, []).append(n.value)
        elif isinstance(n, (ast.For, ast.comprehension)):
            for name in _names(n.target):
                out.setdefault(name, []).append(n.iter)
    return out


def _trace(expr: ast.AST, assigns: dict[str, list[ast.AST]], depth: int = 3) -> set[str]:
    keys = _strings_read(expr)
    if depth == 0:
        return keys
    for name in _names(expr):
        for val in assigns.get(name, []):
            # Stop at collections: tracing a loop variable into the whole document would
            # collect every key in it. One step through `for e in entries` is enough.
            keys |= _strings_read(val) if depth == 1 else _trace(val, assigns, depth - 1)
    return keys


WARN_SINKS = re.compile(r"^(warn|overdue|stale|advis)", re.I)


def _warning_only(cmp: ast.Compare, parents: dict) -> bool:
    """True when the `if` this comparison guards only records a WARNING.

    `check-gate-lifecycle-metadata.py` appends a past `review_after` to `overdue`, which it
    prints as `::warning` and never fails on; counting it would keep the horizon issue
    permanently URGENT about something that turns nothing red. A body counts as warning-only
    when every list it appends to is named warn*/overdue*/stale*/advis*, or it only `continue`s.
    """
    node = parents.get(cmp)
    while node is not None and not isinstance(node, ast.If):
        node = parents.get(node)
    if node is None:
        return False
    sinks, other = set(), False
    for stmt in node.body:
        if isinstance(stmt, ast.Continue):
            sinks.add("continue")
            continue
        call = stmt.value if isinstance(stmt, ast.Expr) else None
        if (isinstance(call, ast.Call) and isinstance(call.func, ast.Attribute)
                and call.func.attr in ("append", "extend") and isinstance(call.func.value, ast.Name)):
            sinks.add(call.func.value.id)
        else:
            other = True
    return bool(sinks) and not other and all(x == "continue" or WARN_SINKS.match(x) for x in sinks)


def fields_in_script(src: str) -> set[str]:
    tree = ast.parse(src)
    fields: set[str] = set()
    fns = [n for n in ast.walk(tree) if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef))]
    for fn in fns:
        if fn.name.startswith(("self_test", "_self_test", "selftest", "test_")):
            continue
        assigns = _assignments(fn)
        now_names = set(NOW_NAMES) | {a.arg for a in fn.args.args if a.arg in NOW_NAMES}
        for name, vals in assigns.items():
            if any(_is_now_expr(v, set()) for v in vals):
                now_names.add(name)
        parents = {c: p for p in ast.walk(fn) for c in ast.iter_child_nodes(p)}
        for n in ast.walk(fn):
            if not (isinstance(n, ast.Compare) and len(n.ops) == 1 and isinstance(n.ops[0], CMP)):
                continue
            left, right = n.left, n.comparators[0]
            # Only the EXPIRY direction is a date bomb: `field < today` / `today > field`.
            # `field > today` is a "dated in the future" or "too far ahead" check, which
            # time can only ever fix, never trigger.
            if isinstance(n.ops[0], (ast.Lt, ast.LtE)):
                field_side, now_side = left, right
            else:
                field_side, now_side = right, left
            if (_is_now_expr(now_side, now_names) and not _is_now_expr(field_side, now_names)
                    and not _warning_only(n, parents)):
                fields |= _trace(field_side, assigns)
    # Keep only keys that look like field names, not format strings or messages.
    return {f for f in fields if re.fullmatch(r"[A-Za-z_][A-Za-z0-9_\-]*", f)}


def derive_fields(root: Path) -> dict[str, set[str]]:
    out = {}
    for p in sorted((root / ".github/scripts").glob("check-*.py")):
        try:
            got = fields_in_script(p.read_text(encoding="utf-8"))
        except SyntaxError:
            continue
        if got:
            out[p.name] = got
    return out


def tracked_data_files(root: Path) -> list[Path]:
    try:
        p = subprocess.run(["git", "-C", str(root), "ls-files", "-z", "*.yaml", "*.yml", "*.json"],
                           capture_output=True, text=True, check=True)
        rels = [r for r in p.stdout.split("\0") if r]
    except (subprocess.CalledProcessError, FileNotFoundError):
        rels = [str(q.relative_to(root)) for ext in ("yaml", "yml", "json") for q in root.rglob(f"*.{ext}")]
    return [root / r for r in rels]


def scan(root: Path, fields: set[str], today: dt.date, warn_days: int) -> list[tuple[dt.date, str, int, str]]:
    horizon = today + dt.timedelta(days=warn_days)
    hits = []
    for f in tracked_data_files(root):
        try:
            text = f.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError):
            continue
        for i, line in enumerate(text.splitlines(), 1):
            m = DATE_LINE.match(line)
            if not m or m.group("key") not in fields:
                continue
            try:
                d = dt.date.fromisoformat(m.group("date"))
            except ValueError:
                continue
            if d <= horizon:
                hits.append((d, str(f.relative_to(root)), i, m.group("key")))
    return sorted(hits)


def report(hits, today: dt.date, warn_days: int) -> None:
    if not hits:
        print(f"  nothing within {warn_days} days")
        return
    for d, rel, line, key in hits:
        left = (d - today).days
        # Wording matches the horizon watch's due-line grep: `due in` / `ALREADY PASSED`.
        when = f"ALREADY PASSED ({-left}d ago)" if left < 0 else f"due in {left}d"
        print(f"  {when}  {d.isoformat()}  {rel}:{line}  {key}")


def self_test() -> int:
    fails = 0

    def case(label: str, ok: bool) -> None:
        nonlocal fails
        print(("ok   " if ok else "FAIL ") + label)
        fails += 0 if ok else 1

    gate = (
        "import datetime as dt\n"
        "def _unprov(entries, today, errors):\n"
        "    for e in entries:\n"
        "        rb = e.get('review_by')\n"
        "        if isinstance(rb, dt.date):\n"
        "            if rb < today:\n"
        "                errors.append('passed')\n"
    )
    case("derivation finds review_by in a config-inventory-shaped gate", fields_in_script(gate) == {"review_by"})
    case("derivation ignores the non-expiry direction (`d > today`: dated in the future)",
         fields_in_script("def f(e, today):\n    d = e['date']\n    return d > today\n") == set())
    case("derivation ignores a warning-only expiry (appends to `overdue`)",
         fields_in_script("def f(g, today):\n    o = []\n    d = g['review_after']\n    if d < today:\n        o.append(1)\n    overdue = []\n    if g['x'] < today:\n        overdue.append(1)\n") == {"review_after"})
    case("derivation ignores a gate that never compares to today",
         fields_in_script("def f(e):\n    return e.get('review_by') < e.get('x')\n") == set())
    with tempfile.TemporaryDirectory() as d:
        root = Path(d)
        (root / ".github/scripts").mkdir(parents=True)
        (root / ".github/scripts/check-config-inventory.py").write_text(gate)
        (root / ".github/config-inventory.yaml").write_text(
            "github:\n  unprovisioned:\n"
            "    - names: [PR_RUNNER_POOL]\n      issue: 1\n      review_by: 2026-12-03\n"
            "    - names: [FAR]\n      issue: 2\n      review_by: 2027-06-01\n"
        )
        today = dt.date(2026, 12, 1)
        derived = set().union(*derive_fields(root).values())
        hits = scan(root, derived, today, 7)
        case("planted review_by 2026-12-03 (T+2) is found",
             [(h[0].isoformat(), h[1], h[3]) for h in hits]
             == [("2026-12-03", ".github/config-inventory.yaml", "review_by")])
        case("a review_by outside the window is not reported", all(h[0].year == 2026 for h in hits))
        case("NEGATIVE: the old scope (target_enforce_date only) misses it",
             scan(root, LEGACY_FIELDS, today, 7) == [])
        case("an expired date is still reported (past is inside every horizon)",
             len(scan(root, derived, dt.date(2026, 12, 4), 0)) == 1)
    # The real tree: the derivation must find the field that froze main on 2026-12-04.
    real = Path(__file__).resolve().parents[2]
    if (real / ".github/scripts/check-config-inventory.py").exists():
        got = derive_fields(real)
        case("real tree: check-config-inventory.py derives review_by",
             "review_by" in got.get("check-config-inventory.py", set()))
    print(f"self-test: {fails} failure(s)")
    return 1 if fails else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--today", default=dt.datetime.now(dt.timezone.utc).date().isoformat())
    ap.add_argument("--warn-days", type=int, default=30)
    ap.add_argument("--list-fields", action="store_true")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    root = Path(a.root).resolve()
    derived = derive_fields(root)
    if a.list_fields:
        for script, fs in derived.items():
            print(f"{script}: {', '.join(sorted(fs))}")
        return 0
    fields = set().union(*derived.values()) if derived else set()
    if not fields:
        # Deriving nothing means the derivation broke, not that nothing is due.
        print("::warning::derived no date fields from .github/scripts/check-*.py -- scan is blind")
    print(f"fields derived from gates: {', '.join(sorted(fields))}")
    today = dt.date.fromisoformat(a.today)
    report(scan(root, fields, today, a.warn_days), today, a.warn_days)
    return 0


if __name__ == "__main__":
    sys.exit(main())
