#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""A new or edited OpenVEX statement must name its product and carry a timestamp.

Issue #12175: most overlays omit `products`. Trivy's `--vex` matcher ignores a
statement that does not name the scanned product, so a human verdict can sit in
git and still not suppress the finding. This gate does not invent PURLs and does
not rewrite historical statements. It fails only when a pull request adds or
changes a statement that still lacks `products[].@id` starting with `pkg:` or
lacks `timestamp`.

Usage:
    check-vex-product-ids.py --base <sha>
    check-vex-product-ids.py --self-test
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path

VEX_DIR = "openbank-libs/governance/vex"


def statement_key(statement: dict) -> str:
    return json.dumps(statement, sort_keys=True, separators=(",", ":"))


def problems(statement: dict) -> list[str]:
    errs = []
    products = statement.get("products")
    if not isinstance(products, list) or not products:
        errs.append("missing products")
    else:
        for product in products:
            pid = product.get("@id") if isinstance(product, dict) else None
            if not isinstance(pid, str) or not pid.startswith("pkg:"):
                errs.append(f"product id is not a purl: {pid!r}")
    if not statement.get("timestamp"):
        errs.append("missing timestamp")
    name = ((statement.get("vulnerability") or {}).get("name")) or "<unnamed>"
    return [f"{name}: {err}" for err in errs]


def load_doc(text: str, label: str) -> dict:
    try:
        doc = json.loads(text)
    except json.JSONDecodeError as exc:
        raise SystemExit(f"{label}: invalid JSON: {exc}") from exc
    if not isinstance(doc, dict) or not isinstance(doc.get("statements"), list):
        raise SystemExit(f"{label}: OpenVEX document has no statements list")
    return doc


def changed_statements(base_text: str | None, head_text: str) -> list[dict]:
    head = load_doc(head_text, "head")
    if base_text is None:
        return list(head["statements"])
    base = load_doc(base_text, "base")
    # Count copies. A set would treat a second identical bare statement as already
    # present, so appending a duplicate would skip the product-id check.
    previous: dict[str, int] = {}
    for statement in base["statements"]:
        if isinstance(statement, dict):
            key = statement_key(statement)
            previous[key] = previous.get(key, 0) + 1
    changed = []
    for statement in head["statements"]:
        if not isinstance(statement, dict):
            continue
        key = statement_key(statement)
        if previous.get(key, 0) > 0:
            previous[key] -= 1
        else:
            changed.append(statement)
    return changed


def git_show(ref: str, path: str) -> str | None:
    res = subprocess.run(["git", "show", f"{ref}:{path}"], capture_output=True, text=True)
    if res.returncode != 0:
        return None
    return res.stdout


def changed_vex_files(base: str) -> list[str]:
    res = subprocess.run(
        ["git", "diff", "--name-only", base, "--", VEX_DIR],
        capture_output=True, text=True, check=True,
    )
    return [line for line in res.stdout.splitlines() if line.endswith(".openvex.json") or line.endswith(".vex.json")]


def check(base: str) -> int:
    findings = []
    files = changed_vex_files(base)
    for path in files:
        # A deleted overlay adds no statement. Reading it would crash the gate.
        if not Path(path).is_file():
            continue
        head = Path(path).read_text()
        for statement in changed_statements(git_show(base, path), head):
            for problem in problems(statement):
                findings.append(f"{path}: {problem}")
    if findings:
        print("VEX statements added or changed without a product purl or timestamp:")
        for finding in findings:
            print(f"  {finding}")
        print("Trivy ignores a verdict that does not name the product (#12175).")
        return 1
    print(f"SUBJECTS={len(files)}")
    print(f"check-vex-product-ids: {len(files)} changed VEX file(s), new statements name their products")
    return 0


def self_test() -> int:
    bare = {
        "vulnerability": {"name": "CVE-2026-1"},
        "status": "not_affected",
        "justification": "vulnerable_code_not_present",
    }
    named = dict(bare)
    named["timestamp"] = "2026-12-19T00:00:00Z"
    named["products"] = [{"@id": "pkg:maven/org.example/lib@1.0.0"}]
    base = json.dumps({"statements": [bare]})
    if changed_statements(base, base):
        print("self-test FAIL: an unchanged bare statement was treated as new")
        return 1
    added = json.dumps({"statements": [bare, named]})
    changed = changed_statements(base, added)
    if len(changed) != 1 or problems(changed[0]):
        print("self-test FAIL: a complete new statement was rejected or missed")
        return 1
    bad = json.dumps({"statements": [bare, dict(bare, status="affected")]})
    bad_changed = changed_statements(base, bad)
    if len(bad_changed) != 1 or not problems(bad_changed[0]):
        print("self-test FAIL: a new statement without products was accepted")
        return 1
    edited = dict(bare)
    edited["products"] = [{"@id": "pkg:maven/org.example/lib@1.0.0"}]
    edited["timestamp"] = "2026-12-19T00:00:00Z"
    repaired = changed_statements(base, json.dumps({"statements": [edited]}))
    if len(repaired) != 1 or problems(repaired[0]):
        print("self-test FAIL: adding products and timestamp to an existing statement was rejected")
        return 1
    products_only = dict(bare)
    products_only["products"] = [{"@id": "pkg:maven/org.example/lib@1.0.0"}]
    partial = changed_statements(base, json.dumps({"statements": [products_only]}))
    if len(partial) != 1 or "missing timestamp" not in " ".join(problems(partial[0])):
        print("self-test FAIL: a products-only repair without a timestamp was accepted")
        return 1
    duplicated = changed_statements(base, json.dumps({"statements": [bare, bare]}))
    if len(duplicated) != 1 or not problems(duplicated[0]):
        print("self-test FAIL: a second identical bare statement was treated as unchanged")
        return 1
    print("self-test ok: vex product ids")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if not args.base:
        print("::error::PR_DIFF_BASE is empty — refusing to run vacuously")
        return 2
    return check(args.base)


if __name__ == "__main__":
    sys.exit(main())
