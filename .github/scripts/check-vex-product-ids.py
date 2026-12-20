#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""A new or edited OpenVEX statement must name a real product and carry a timestamp.

Issue #12175: most overlays omit `products`. Trivy's `--vex` matcher ignores a
statement that does not name the scanned product, so a human verdict can sit in
git and still not suppress the finding. This gate does not invent PURLs and does
not rewrite historical statements. It fails only when a pull request adds or
changes a statement whose product is missing, is not a purl, names a package
this repository does not resolve, or whose timestamp is not RFC 3339.

Usage:
    check-vex-product-ids.py --base <sha>
    check-vex-product-ids.py --self-test
"""
from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from datetime import datetime
from pathlib import Path
from urllib.parse import unquote

VEX_DIR = "openbank-libs/governance/vex"
MAVEN_METADATA = Path("gradle/verification-metadata.xml")
NPM_LOCK = Path("openbank-admin-ui/package-lock.json")
PURL = re.compile(
    r"^pkg:(?P<type>[a-z0-9.+-]+)/(?P<path>[^@?#]+)"
    r"(?:@(?P<version>[^?#]+))?"
    r"(?:\?[^#]*)?(?:#.*)?$"
)
RFC3339 = re.compile(
    r"^\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$"
)


def statement_key(statement: dict) -> str:
    return json.dumps(statement, sort_keys=True, separators=(",", ":"))


def product_purl(product: object) -> str | None:
    if not isinstance(product, dict):
        return None
    pid = product.get("@id")
    if isinstance(pid, str) and pid:
        return pid
    identifiers = product.get("identifiers")
    if isinstance(identifiers, dict):
        purl = identifiers.get("purl")
        if isinstance(purl, str) and purl:
            return purl
    return None


def parse_purl(value: str) -> tuple[str, str, str] | None:
    match = PURL.fullmatch(value)
    if not match:
        return None
    path = unquote(match.group("path")).strip("/")
    if not path or path.endswith("/"):
        return None
    parts = [part for part in path.split("/") if part]
    if not parts:
        return None
    name = parts[-1]
    namespace = "/".join(parts[:-1])
    if not name:
        return None
    return match.group("type"), namespace, name


def rfc3339(value: object) -> bool:
    if not isinstance(value, str) or not RFC3339.fullmatch(value):
        return False
    text = value[:-1] + "+00:00" if value.endswith("Z") else value
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        return False
    return parsed.tzinfo is not None


def load_maven_products(root: Path) -> set[tuple[str, str]]:
    path = root / MAVEN_METADATA
    if not path.is_file():
        raise SystemExit(f"{MAVEN_METADATA}: missing — refusing to accept maven products blindly")
    tree = ET.parse(path)
    found: set[tuple[str, str]] = set()
    for component in tree.iter():
        if component.tag.endswith("component"):
            group = component.attrib.get("group")
            name = component.attrib.get("name")
            if group and name:
                found.add((group, name))
    if not found:
        raise SystemExit(f"{MAVEN_METADATA}: no components — refusing to accept maven products blindly")
    return found


def load_npm_products(root: Path) -> set[str]:
    path = root / NPM_LOCK
    if not path.is_file():
        raise SystemExit(f"{NPM_LOCK}: missing — refusing to accept npm products blindly")
    doc = json.loads(path.read_text())
    packages = doc.get("packages")
    if not isinstance(packages, dict):
        raise SystemExit(f"{NPM_LOCK}: no packages map")
    found: set[str] = set()
    marker = "node_modules/"
    for key in packages:
        # Nested installs are stored as parent/node_modules/name, not only at the top level.
        idx = key.rfind(marker)
        if idx < 0:
            continue
        name = key[idx + len(marker) :]
        if name:
            found.add(name)
    return found


def inventory(root: Path | None = None) -> dict[str, object]:
    base = root or Path(".")
    return {
        "maven": load_maven_products(base),
        "npm": load_npm_products(base),
    }


def product_problem(purl: str, resolved: dict[str, object]) -> str | None:
    parsed = parse_purl(purl)
    if parsed is None:
        return f"product id is not a purl: {purl!r}"
    kind, namespace, name = parsed
    if kind == "maven":
        if not namespace or (namespace, name) not in resolved["maven"]:
            return f"product id does not name a resolved package: {purl!r}"
    elif kind == "npm":
        package = f"{namespace}/{name}" if namespace else name
        if package not in resolved["npm"]:
            return f"product id does not name a resolved package: {purl!r}"
    elif kind == "generic" and purl.startswith("pkg:generic/openbank-fleet/") and name:
        # Fleet statements are required to use this purl. Maven and npm cannot name them.
        return None
    else:
        return f"product id does not name a resolved package: {purl!r}"
    return None


def problems(statement: dict, resolved: dict[str, object] | None = None) -> list[str]:
    resolved = resolved or inventory()
    errs = []
    products = statement.get("products")
    if not isinstance(products, list) or not products:
        errs.append("missing products")
    else:
        for product in products:
            purl = product_purl(product)
            if purl is None:
                errs.append(f"product id is not a purl: {purl!r}")
                continue
            problem = product_problem(purl, resolved)
            if problem:
                errs.append(problem)
    if not rfc3339(statement.get("timestamp")):
        errs.append("missing timestamp" if not statement.get("timestamp") else "timestamp is not RFC 3339")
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
        statements = head["statements"]
    else:
        base = load_doc(base_text, "base")
        # Count copies. A set would treat a second identical bare statement as already
        # present, so appending a duplicate would skip the product-id check.
        previous: dict[str, int] = {}
        for statement in base["statements"]:
            if isinstance(statement, dict):
                key = statement_key(statement)
                previous[key] = previous.get(key, 0) + 1
        statements = []
        for statement in head["statements"]:
            if not isinstance(statement, dict):
                statements.append(statement)
                continue
            key = statement_key(statement)
            if previous.get(key, 0) > 0:
                previous[key] -= 1
            else:
                statements.append(statement)
    changed = []
    for statement in statements:
        if not isinstance(statement, dict):
            changed.append({"vulnerability": {"name": "<non-object>"}, "products": None})
            continue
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
    resolved = inventory()
    for path in files:
        # A deleted overlay adds no statement. Reading it would crash the gate.
        if not Path(path).is_file():
            continue
        head = Path(path).read_text()
        for statement in changed_statements(git_show(base, path), head):
            for problem in problems(statement, resolved):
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


def _write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)


def _git(repo: Path, *args: str) -> None:
    subprocess.run(["git", *args], cwd=repo, check=True, capture_output=True, text=True)


def self_test() -> int:
    bare = {
        "vulnerability": {"name": "CVE-2026-1"},
        "status": "not_affected",
        "justification": "vulnerable_code_not_present",
    }
    named = dict(bare)
    named["timestamp"] = "2026-12-19T00:00:00Z"
    named["products"] = [{"@id": "pkg:maven/org.example/lib@1.0.0"}]
    resolved = {"maven": {("org.example", "lib")}, "npm": {"katex", "fdir"}}
    base = json.dumps({"statements": [bare]})
    if changed_statements(base, base):
        print("self-test FAIL: an unchanged bare statement was treated as new")
        return 1
    added = json.dumps({"statements": [bare, named]})
    changed = changed_statements(base, added)
    if len(changed) != 1 or problems(changed[0], resolved):
        print("self-test FAIL: a complete new statement was rejected or missed")
        return 1
    bad = json.dumps({"statements": [bare, dict(bare, status="affected")]})
    bad_changed = changed_statements(base, bad)
    if len(bad_changed) != 1 or not problems(bad_changed[0], resolved):
        print("self-test FAIL: a new statement without products was accepted")
        return 1
    edited = dict(bare)
    edited["products"] = [{"identifiers": {"purl": "pkg:maven/org.example/lib@1.0.0"}}]
    edited["timestamp"] = "2026-12-19T00:00:00Z"
    repaired = changed_statements(base, json.dumps({"statements": [edited]}))
    if len(repaired) != 1 or problems(repaired[0], resolved):
        print("self-test FAIL: an OpenVEX identifiers.purl product was rejected")
        return 1
    products_only = dict(bare)
    products_only["products"] = [{"@id": "pkg:maven/org.example/lib@1.0.0"}]
    partial = changed_statements(base, json.dumps({"statements": [products_only]}))
    if len(partial) != 1 or "missing timestamp" not in " ".join(problems(partial[0], resolved)):
        print("self-test FAIL: a products-only repair without a timestamp was accepted")
        return 1
    duplicated = changed_statements(base, json.dumps({"statements": [bare, bare]}))
    if len(duplicated) != 1 or not problems(duplicated[0], resolved):
        print("self-test FAIL: a second identical bare statement was treated as unchanged")
        return 1
    for label, product, stamp in (
        ("bare pkg:", {"@id": "pkg:"}, "2026-12-19T00:00:00Z"),
        ("unrelated maven", {"@id": "pkg:maven/com.unrelated/other-lib@9.9.9"}, "2026-12-19T00:00:00Z"),
        ("yesterday", {"@id": "pkg:maven/org.example/lib@1.0.0"}, "yesterday"),
        ("week date", {"@id": "pkg:maven/org.example/lib@1.0.0"}, "2026-W51-6T00:00:00+00:00"),
        ("basic time", {"@id": "pkg:maven/org.example/lib@1.0.0"}, "20261219T000000Z"),
        ("space separator", {"@id": "pkg:maven/org.example/lib@1.0.0"}, "2026-12-19 00:00:00Z"),
        ("generic purl", {"@id": "pkg:generic/totally-unrelated/fake@1.0.0"}, "2026-12-19T00:00:00Z"),
        ("hour 24", {"@id": "pkg:maven/org.example/lib@1.0.0"}, "2026-12-19T24:00:00Z"),
    ):
        sample = dict(bare)
        sample["products"] = [product]
        sample["timestamp"] = stamp
        if not problems(sample, resolved):
            print(f"self-test FAIL: {label} was accepted")
            return 1
    fleet = dict(bare)
    fleet["products"] = [{"@id": "pkg:generic/openbank-fleet/base-image@*"}]
    fleet["timestamp"] = "2026-12-19T00:00:00Z"
    if problems(fleet, resolved):
        print("self-test FAIL: a fleet purl was rejected")
        return 1
    nested = dict(bare)
    nested["products"] = [{"@id": "pkg:npm/fdir@6.5.0"}]
    nested["timestamp"] = "2026-12-19T00:00:00Z"
    if problems(nested, resolved):
        print("self-test FAIL: a nested npm package was rejected")
        return 1

    with tempfile.TemporaryDirectory() as tmp:
        repo = Path(tmp)
        overlay = repo / VEX_DIR / "account-service.openvex.json"
        fleet_doc = repo / VEX_DIR / "_fleet.vex.json"
        _write(overlay, json.dumps({"statements": [bare]}))
        _write(fleet_doc, json.dumps({"statements": []}))
        _write(
            repo / MAVEN_METADATA,
            """<?xml version="1.0" encoding="UTF-8"?>
<verification-metadata>
  <components>
    <component group="org.example" name="lib" version="1.0.0"/>
  </components>
</verification-metadata>
""",
        )
        _write(
            repo / NPM_LOCK,
            json.dumps(
                {
                    "packages": {
                        "node_modules/katex": {"version": "0.18.2"},
                        "node_modules/tinyglobby/node_modules/fdir": {"version": "6.5.0"},
                    }
                }
            ),
        )
        _git(repo, "init")
        _git(repo, "config", "user.email", "self-test@example.invalid")
        _git(repo, "config", "user.name", "self-test")
        _git(repo, "config", "commit.gpgsign", "false")
        _git(repo, "add", ".")
        _git(repo, "commit", "-m", "base")
        base_sha = subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=repo, check=True, capture_output=True, text=True
        ).stdout.strip()
        script = Path(__file__).resolve()

        def run_check() -> int:
            return subprocess.run(
                [sys.executable, str(script), "--base", base_sha],
                cwd=repo, capture_output=True, text=True,
            ).returncode

        if run_check() != 0:
            print("self-test FAIL: check() rejected an unchanged overlay")
            return 1
        bad_cases = {
            "pkg:": {"@id": "pkg:"},
            "unrelated": {"@id": "pkg:maven/com.unrelated/other-lib@9.9.9"},
        }
        for label, product in bad_cases.items():
            statement = dict(named)
            statement["products"] = [product]
            _write(overlay, json.dumps({"statements": [bare, statement]}))
            if run_check() == 0:
                print(f"self-test FAIL: check() accepted {label}")
                return 1
        yesterday = dict(named)
        yesterday["timestamp"] = "yesterday"
        _write(overlay, json.dumps({"statements": [bare, yesterday]}))
        if run_check() == 0:
            print("self-test FAIL: check() accepted timestamp yesterday")
            return 1
        for stamp in (
            "2026-W51-6T00:00:00+00:00",
            "20261219T000000Z",
            "2026-12-19 00:00:00Z",
        ):
            loose = dict(named)
            loose["timestamp"] = stamp
            _write(overlay, json.dumps({"statements": [bare, loose]}))
            if run_check() == 0:
                print(f"self-test FAIL: check() accepted non-RFC3339 timestamp {stamp}")
                return 1
        generic = dict(named)
        generic["products"] = [{"@id": "pkg:generic/totally-unrelated/fake@1.0.0"}]
        _write(overlay, json.dumps({"statements": [bare, generic]}))
        if run_check() == 0:
            print("self-test FAIL: check() accepted an unresolved generic purl")
            return 1
        hour24 = dict(named)
        hour24["timestamp"] = "2026-12-19T24:00:00Z"
        _write(overlay, json.dumps({"statements": [bare, hour24]}))
        if run_check() == 0:
            print("self-test FAIL: check() accepted hour 24")
            return 1
        fleet_statement = dict(named)
        fleet_statement["products"] = [{"@id": "pkg:generic/openbank-fleet/base-image@*"}]
        _write(fleet_doc, json.dumps({"statements": [fleet_statement]}))
        _write(overlay, json.dumps({"statements": [bare]}))
        if run_check() != 0:
            print("self-test FAIL: check() rejected a fleet purl")
            return 1
        good = dict(named)
        good["products"] = [{"identifiers": {"purl": "pkg:maven/org.example/lib@1.0.0"}}]
        _write(overlay, json.dumps({"statements": [bare, good]}))
        if run_check() != 0:
            print("self-test FAIL: check() rejected a complete identifiers.purl statement")
            return 1
        nested_npm = dict(named)
        nested_npm["products"] = [{"@id": "pkg:npm/fdir@6.5.0"}]
        _write(overlay, json.dumps({"statements": [bare, nested_npm]}))
        _write(fleet_doc, json.dumps({"statements": []}))
        if run_check() != 0:
            print("self-test FAIL: check() rejected a nested npm package")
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
