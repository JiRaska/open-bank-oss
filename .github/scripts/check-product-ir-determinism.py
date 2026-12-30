#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""ADR-0352 §8 `product-ir-determinism`: every golden scenario runs twice in one JVM and produces
byte-identical canonical instruction lists; the set is then compared across every supported
`irVersion` against the documented equivalence table.

TWO HALVES, AND WHERE EACH RUNS
    The JVM half is `GoldenDeterminismTest` in openbank-libs-testing (`:openbank-libs-testing:test`,
    run by the module's CI lane): it loads every scenario the committed index names, evaluates it
    twice through the one pure interpreter, and asserts the canonical bytes — hash included — are
    identical. This script cannot run a JVM inside the gate budget, so it holds the STATIC
    invariants that make that test mean what it says, and (with --junit-xml) reads its verdict:

      * every scenario file under product-golden/ is listed in index.txt and vice versa — a scenario
        the index does not name is one the determinism test never opened;
      * every scenario parses as JSON and its revision's irVersion is a supported version;
      * GoldenDeterminismTest exists, is not @Disabled, and the module's test task does not exclude it;
      * with --junit-xml <dir>: the test's JUnit report lists one PASSED dynamic test per scenario.

    CROSS-irVersion HALF: with exactly one supported version there is nothing to compare, and this
    script SAYS SO on every run (`cross-irVersion equivalence: NO-OP (one supported irVersion)`)
    instead of passing silently. With two, the pair must have a row in EQUIVALENCE below, and
    GoldenDeterminismTest must carry the comparison the row names: every golden scenario authored
    under the older version is re-tagged with the newer one and must produce the same canonical
    instruction bytes once irVersion and revisionHash are mapped back. A supported pair with no row,
    or a row whose comparison test is gone, is red.

SCOPE is derived from the filesystem (every *.json under a product-golden/ directory) and from
IrVersion.SUPPORTED in the Kotlin source. Prints SUBJECTS=<n scenarios>.

MODES: advisory (::warning, exit 0) unless --enforce. rules.yaml: product_ir_determinism.

Usage: check-product-ir-determinism.py [--root DIR] [--junit-xml DIR] [--enforce] | --self-test
"""

from __future__ import annotations

import argparse
import contextlib
import io
import json
import pathlib
import re
import sys
import tempfile
import xml.etree.ElementTree as ET

GOLDEN_DIR_NAME = "product-golden"
INDEX = "index.txt"
TEST_CLASS = "GoldenDeterminismTest"
TEST_FILE = f"openbank-libs-testing/src/test/kotlin/com/openbank/libs/testing/product/{TEST_CLASS}.kt"
TESTING_BUILD = "openbank-libs-testing/build.gradle.kts"
IR_VERSION_SOURCE = "openbank-libs-domain/src/main/kotlin/com/openbank/libs/product/ir/ProductIr.kt"
SKIP_DIRS = {"build", "node_modules", ".git", ".gradle"}
SUPPORTED_RE = re.compile(r"val SUPPORTED:\s*Set<Int>\s*=\s*setOf\(([^)]*)\)")

# The documented equivalence table (ADR-0352 §8: "identical, or a listed intentional difference").
# For each supported (older, newer) pair: its KIND, the @TestFactory that re-runs every older golden under
# the newer version, and — for the listed-difference kind — every intentional difference, each with the
# @Test that demonstrates it. Kinds:
#   identical            every revision of the older version behaves byte-identically when re-tagged
#                        (modulo irVersion and revisionHash). No differences may be listed.
#   listed-differences   the older goldens re-tagged are byte-identical, AND the newer version
#                        intentionally differs for some older revisions outside the golden set; each such
#                        difference is listed and must have its own @Test. At least one must be listed,
#                        otherwise the kind is a lie and the row must say `identical`.
# (1, 2) is listed-differences: IR v2 reads a running balance / accrued within one evaluation (#14210), so
# a v1 revision that acts twice on the same balance in one hook (capitalise then accrue, fee then fee, ...)
# evaluates differently when re-tagged; no golden does. openbank-libs/docs/product-ir.md documents it.
EQUIVALENCE_KINDS = ("identical", "listed-differences")
EQUIVALENCE: dict[tuple[int, int], dict] = {
    (1, 2): {
        "kind": "listed-differences",
        "goldens": "re-tagged as the newer irVersion",
        "differences": {
            "running-state": "capitalise then accrue on one hook differs between v1 and v2",
            "later-term": "an early withdrawal after a roll-over differs between v1 and v2",
        },
    },
}


def row_findings(pair: tuple[int, int], row: dict, test_text: str | None) -> list[str]:
    """What is wrong with one equivalence row against the test file that must assert it."""
    f: list[str] = []
    kind, diffs = row.get("kind"), row.get("differences") or {}
    label = f"{pair[0]} -> {pair[1]}"
    if kind not in EQUIVALENCE_KINDS:
        f.append(f"equivalence row {label}: kind {kind!r} is not one of {list(EQUIVALENCE_KINDS)}")
    if kind == "identical" and diffs:
        f.append(f"equivalence row {label}: kind 'identical' cannot list differences {sorted(diffs)}")
    if kind == "listed-differences" and not diffs:
        f.append(f"equivalence row {label}: kind 'listed-differences' lists none — say 'identical' if that is true")
    if test_text is None:
        return f
    if not has_test_fn(test_text, row.get("goldens", ""), "TestFactory"):
        f.append(f"{TEST_FILE}: no @TestFactory whose name contains '{row.get('goldens')}' — the {label} equivalence row is asserted by nothing")
    for name, phrase in sorted(diffs.items()):
        if not has_test_fn(test_text, phrase, "Test"):
            f.append(f"{TEST_FILE}: no @Test whose name contains '{phrase}' — listed difference '{name}' of {label} is demonstrated by nothing")
    return f


def golden_dirs(root: pathlib.Path) -> list[pathlib.Path]:
    out = []
    for d in sorted(root.rglob(GOLDEN_DIR_NAME)):
        if d.is_dir() and not any(p in SKIP_DIRS for p in d.relative_to(root).parts):
            out.append(d)
    return out


def supported_versions(root: pathlib.Path) -> set[int] | None:
    src = root / IR_VERSION_SOURCE
    if not src.is_file():
        return None
    m = SUPPORTED_RE.search(src.read_text(encoding="utf-8"))
    if not m:
        return None
    text = src.read_text(encoding="utf-8")
    consts = {k: int(v) for k, v in re.findall(r"const val (\w+): Int = (\d+)", text)}
    out: set[int] = set()
    for tok in (x.strip() for x in m.group(1).split(",") if x.strip()):
        if tok.isdigit():
            out.add(int(tok))
        elif tok in consts:
            out.add(consts[tok])
        else:
            return None
    return out


# One left-to-right scan, so whichever construct STARTS first wins: a `//` inside a string is string,
# a quote inside a comment is comment. Raw strings before plain ones, so `"""` is not read as `""` + `"`.
_KOTLIN_TOKENS = re.compile(
    r'"""(?:.|\n)*?"""'           # raw string
    r'|"(?:\\.|[^"\\\n])*"'        # plain string with escapes
    r"|'(?:\\.|[^'\\\n])+'"        # char literal
    r"|/\*(?:.|\n)*?\*/"           # block comment / KDoc
    r"|//[^\n]*"                   # line comment
)


def _strip_kotlin_comments(text: str) -> str:
    """Removes comments AND string literals (each replaced by an empty literal), so neither can make a
    phrase look like code nor eat the code after it."""
    def repl(m: re.Match) -> str:
        t = m.group(0)
        return '""' if t.startswith('"') or t.startswith("'") else ""
    return _KOTLIN_TOKENS.sub(repl, text)


def has_test_fn(text: str, phrase: str, annotation: str) -> bool:
    """True only when an `@<annotation> fun `...`` whose backticked NAME contains [phrase] exists in code —
    a comment, a KDoc or a string literal carrying the phrase does not count."""
    if not phrase:
        return False
    code = _strip_kotlin_comments(text)
    for m in re.finditer(rf"@{annotation}\s+fun\s+`([^`]*)`", code):
        if phrase in m.group(1):
            return True
    return False


def static_findings(root: pathlib.Path) -> tuple[list[str], list[str], list[str]]:
    """Return (findings, notices, scenario names)."""
    findings: list[str] = []
    notices: list[str] = []
    names: list[str] = []
    supported = supported_versions(root)
    if supported is None:
        findings.append(f"{IR_VERSION_SOURCE}: cannot read IrVersion.SUPPORTED — the cross-version half has no input")
    elif len(supported) == 1:
        notices.append(f"cross-irVersion equivalence: NO-OP (one supported irVersion: {sorted(supported)}) — nothing to compare until a second version ships")
    else:
        pair = tuple(sorted(supported))
        row = EQUIVALENCE.get(pair) if len(pair) == 2 else None
        if row is None:
            findings.append(f"{IR_VERSION_SOURCE}: supported irVersions {list(pair)} have no row in this script's equivalence table — add it before a second version ships")
        else:
            notices.append(f"cross-irVersion equivalence: {pair[0]} -> {pair[1]} is {row['kind']} (goldens: '{row['goldens']}'; listed differences: {sorted(row.get('differences') or {})})")
            test = root / TEST_FILE
            findings += row_findings(pair, row, test.read_text(encoding="utf-8") if test.is_file() else None)
    dirs = golden_dirs(root)
    if not dirs:
        findings.append(f"no {GOLDEN_DIR_NAME}/ directory found — the determinism test has nothing to run")
    for d in dirs:
        rel = d.relative_to(root)
        files = sorted(p.name for p in d.glob("*.json"))
        index = d / INDEX
        if not index.is_file():
            findings.append(f"{rel}: no {INDEX} — the determinism test discovers scenarios through it")
            listed: list[str] = []
        else:
            listed = [ln.strip() for ln in index.read_text(encoding="utf-8").splitlines() if ln.strip() and not ln.strip().startswith("#")]
        for f in files:
            if f not in listed:
                findings.append(f"{rel}/{f}: scenario file not listed in {INDEX} — the determinism test never opens it")
        for f in listed:
            if f not in files:
                findings.append(f"{rel}/{INDEX}: lists {f!r}, which does not exist")
        for f in files:
            try:
                doc = json.loads((d / f).read_text(encoding="utf-8"))
            except ValueError as e:
                findings.append(f"{rel}/{f}: not valid JSON ({e})")
                continue
            rev = doc.get("revision") if isinstance(doc, dict) else None
            if not isinstance(rev, dict) or "steps" not in doc:
                findings.append(f"{rel}/{f}: not a golden scenario (needs 'revision' and 'steps')")
                continue
            if supported is not None and rev.get("irVersion") not in supported:
                findings.append(f"{rel}/{f}: revision irVersion {rev.get('irVersion')!r} is not a supported version {sorted(supported)}")
            if not isinstance(doc.get("name"), str) or doc["name"] != f.removesuffix(".json"):
                findings.append(f"{rel}/{f}: 'name' must equal the file name without .json (it is the test id)")
            names.append(f)
    test = root / TEST_FILE
    if not test.is_file():
        findings.append(f"{TEST_FILE}: missing — the JVM half of this gate does not exist")
    else:
        text = test.read_text(encoding="utf-8")
        if "@Disabled" in text:
            findings.append(f"{TEST_FILE}: carries @Disabled — the JVM half is switched off")
        if "GoldenScenarios.names()" not in text:
            findings.append(f"{TEST_FILE}: does not iterate GoldenScenarios.names() — its scope is not the committed index")
    build = root / TESTING_BUILD
    if build.is_file() and re.search(rf"exclude[^\n]*{TEST_CLASS}", build.read_text(encoding="utf-8")):
        findings.append(f"{TESTING_BUILD}: excludes {TEST_CLASS} from the test task")
    return findings, notices, names


def listed_difference_tests(root: pathlib.Path) -> list[str]:
    """The test-function phrases of the active equivalence row's listed differences (none when one version)."""
    supported = supported_versions(root) or set()
    row = EQUIVALENCE.get(tuple(sorted(supported))) if len(supported) == 2 else None
    return sorted((row or {}).get("differences", {}).values())


def junit_findings(junit_dir: pathlib.Path, names: list[str], differences: list[str] | None = None) -> list[str]:
    findings: list[str] = []
    reports = sorted(junit_dir.rglob(f"TEST-*{TEST_CLASS}.xml"))
    if not reports:
        return [f"{junit_dir}: no JUnit report for {TEST_CLASS} — the JVM half did not run"]
    passed: set[str] = set()
    for rep in reports:
        for tc in ET.parse(rep).getroot().iter("testcase"):
            name = tc.get("name", "")
            if tc.find("failure") is None and tc.find("error") is None and tc.find("skipped") is None:
                passed.add(name)
            else:
                findings.append(f"{rep.name}: {name} did not pass")
    for n in names:
        if n not in passed:
            findings.append(f"{TEST_CLASS}: no passed test case for scenario {n}")
    # A listed difference is only demonstrated by a test that RAN and PASSED — its source existing is not enough.
    for phrase in differences or []:
        if not any(name == f"{phrase}()" or phrase in name for name in passed):
            findings.append(f"{TEST_CLASS}: no passed test case for listed difference '{phrase}'")
    return findings


def run(root: pathlib.Path, junit: pathlib.Path | None, enforce: bool) -> int:
    findings, notices, names = static_findings(root)
    print(f"SUBJECTS={len(names)}")
    if junit is not None:
        findings += junit_findings(junit, names, listed_difference_tests(root))
    for n in notices:
        print(f"::notice::{n}")
    for f in findings:
        print(f"::{'error' if enforce else 'warning'}::{f}")
    if not names and not findings:
        findings.append("no golden scenario found — refusing to report a pass")
        print(f"::error::{findings[-1]}")
        return 1
    if findings:
        print(f"product-ir-determinism: {len(findings)} finding(s)" + ("" if enforce else " — ADVISORY mode, not failing the build"))
        return 1 if enforce else 0
    print(f"product-ir-determinism: OK — {len(names)} scenario(s) indexed and well-formed, {TEST_CLASS} present" + (", JUnit verdict green" if junit else ""))
    return 0


# --------------------------------------------------------------------------------------------
# Self-test: negatives first.
# --------------------------------------------------------------------------------------------

def _fixture(root: pathlib.Path, scenarios: dict[str, dict], index: list[str] | None, supported: str = "V1", test_text: str | None = None) -> None:
    g = root / "openbank-libs-testing/src/main/resources" / GOLDEN_DIR_NAME
    g.mkdir(parents=True)
    for name, doc in scenarios.items():
        (g / name).write_text(json.dumps(doc), encoding="utf-8")
    if index is not None:
        (g / INDEX).write_text("\n".join(index) + "\n", encoding="utf-8")
    src = root / IR_VERSION_SOURCE
    src.parent.mkdir(parents=True)
    src.write_text(f"object IrVersion {{ const val V1: Int = 1\n const val V2: Int = 2\n val SUPPORTED: Set<Int> = setOf({supported}) }}\n", encoding="utf-8")
    t = root / TEST_FILE
    t.parent.mkdir(parents=True)
    t.write_text(test_text if test_text is not None else "class GoldenDeterminismTest { fun x() = GoldenScenarios.names().map { it } }\n", encoding="utf-8")
    (root / TESTING_BUILD).parent.mkdir(parents=True, exist_ok=True)
    (root / TESTING_BUILD).write_text("tasks.test { useJUnitPlatform() }\n", encoding="utf-8")


def _scenario(name: str, version: int = 1) -> dict:
    return {"name": name.removesuffix(".json"), "revision": {"irVersion": version, "hooks": {}}, "state": {}, "steps": []}


def _junit(root: pathlib.Path, cases: dict[str, bool]) -> pathlib.Path:
    d = root / "junit"
    d.mkdir()
    failure = '<failure message="boom"/>'
    body = "".join(
        f'<testcase name="{n}" classname="x.{TEST_CLASS}" time="0.1">{"" if ok else failure}</testcase>'
        for n, ok in cases.items()
    )
    (d / f"TEST-x.{TEST_CLASS}.xml").write_text(f'<testsuite name="x.{TEST_CLASS}" tests="{len(cases)}">{body}</testsuite>', encoding="utf-8")
    return d


def self_test() -> int:
    ok = True

    def case(label, want_exit, text, scenarios, index, junit_cases=None, **kw):
        nonlocal ok
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            _fixture(root, scenarios, index, **kw)
            junit = _junit(root, junit_cases) if junit_cases is not None else None
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                got = run(root, junit, enforce=True)
            good = got == want_exit and text in buf.getvalue()
            ok &= good
            print(f"  [{'ok' if good else 'WRONG'}] {label}: exit {got} (want {want_exit})")
            if not good:
                print(buf.getvalue())

    # Every fixture demonstrates every difference the live table lists, so adding a row entry needs no edit here.
    phrases = list(EQUIVALENCE[(1, 2)]["differences"].values())
    diff_tests = "".join(f"    @Test\n    fun `{p}`() = 1\n" for p in phrases)

    a, b = "a.json", "b.json"
    case("a scenario file missing from the index is red", 1, "b.json: scenario file not listed", {a: _scenario(a), b: _scenario(b)}, [a])
    case("an index entry with no file is red", 1, "lists 'ghost.json', which does not exist", {a: _scenario(a)}, [a, "ghost.json"])
    case("no index at all is red", 1, "no index.txt", {a: _scenario(a)}, None)
    case("an unsupported irVersion in a scenario is red", 1, "irVersion 2 is not a supported version [1]", {a: _scenario(a, 2)}, [a])
    case("a name that is not the file name is red", 1, "'name' must equal the file name", {a: {**_scenario(a), "name": "other"}}, [a])
    case("a @Disabled determinism test is red", 1, "carries @Disabled", {a: _scenario(a)}, [a], test_text="@Disabled class GoldenDeterminismTest { val n = GoldenScenarios.names() }")
    case("a determinism test not scoped to the index is red", 1, "does not iterate GoldenScenarios.names()", {a: _scenario(a)}, [a], test_text="class GoldenDeterminismTest { fun x() = 1 }")
    case("two supported versions without an equivalence row is red", 1, "have no row in this script's equivalence table", {a: _scenario(a)}, [a], supported="V1, 3")
    case("an equivalence row whose test is gone is red", 1, "is asserted by nothing", {a: _scenario(a)}, [a], supported="V1, V2")
    case("an equivalence row with its test is green", 0, "cross-irVersion equivalence: 1 -> 2 is listed-differences", {a: _scenario(a)}, [a], supported="V1, V2",
         test_text="class GoldenDeterminismTest { fun x() = GoldenScenarios.names()\n    @TestFactory\n    fun `every golden re-tagged as the newer irVersion is identical`() = 1\n" + diff_tests + "}\n")
    case("an equivalence row whose phrase is only in a comment is red", 1, "is asserted by nothing", {a: _scenario(a)}, [a], supported="V1, V2",
         test_text="class GoldenDeterminismTest { fun x() = GoldenScenarios.names() }\n// @TestFactory fun `every golden re-tagged as the newer irVersion`\n")
    case("an equivalence row whose phrase is only in a string literal is red", 1, "is asserted by nothing", {a: _scenario(a)}, [a], supported="V1, V2",
         test_text='class GoldenDeterminismTest { fun x() = GoldenScenarios.names()\n    val s = "@TestFactory fun `every golden re-tagged as the newer irVersion`"\n    val r = """\n@TestFactory\nfun `every golden re-tagged as the newer irVersion`() = 1\n"""\n}\n')
    case("a real @TestFactory with // inside a string on the same line is green", 0, "cross-irVersion equivalence: 1 -> 2 is listed-differences", {a: _scenario(a)}, [a], supported="V1, V2",
         test_text='class GoldenDeterminismTest { fun x() = GoldenScenarios.names()\n    val u = "http://x"; @TestFactory fun `every golden re-tagged as the newer irVersion`() = listOf(u, "a//b").size\n' + diff_tests + "}\n")
    case("an equivalence row whose phrase names a plain @Test is red", 1, "is asserted by nothing", {a: _scenario(a)}, [a], supported="V1, V2",
         test_text="class GoldenDeterminismTest { fun x() = GoldenScenarios.names()\n    @Test\n    fun `every golden re-tagged as the newer irVersion`() = 1 }\n")
    case("a failed JUnit case is red", 1, "a.json did not pass", {a: _scenario(a)}, [a], junit_cases={a: False})
    case("a scenario absent from the JUnit report is red", 1, "no passed test case for scenario b.json", {a: _scenario(a), b: _scenario(b)}, [a, b], junit_cases={a: True})
    case("green static run says the cross-version half is a no-op", 0, "cross-irVersion equivalence: NO-OP", {a: _scenario(a), b: _scenario(b)}, [a, b])
    case("green static run reports SUBJECTS=2", 0, "SUBJECTS=2", {a: _scenario(a), b: _scenario(b)}, [a, b])
    diff_test = ("class GoldenDeterminismTest { fun x() = GoldenScenarios.names()\n    @TestFactory\n"
                 "    fun `every golden re-tagged as the newer irVersion is identical`() = 1\n" + diff_tests + "}\n")
    passed = {a: True, **{f"{p}()": True for p in phrases}}
    for p in phrases:
        missing = f"no passed test case for listed difference '{p}'"
        case(f"a listed difference whose JUnit case FAILED is red ({p})", 1, missing, {a: _scenario(a)}, [a], supported="V1, V2",
             test_text=diff_test, junit_cases={**passed, f"{p}()": False})
        case(f"a listed difference absent from the JUnit report is red ({p})", 1, missing, {a: _scenario(a)}, [a], supported="V1, V2",
             test_text=diff_test, junit_cases={k: v for k, v in passed.items() if k != f"{p}()"})
        case(f"a listed difference with no @Test in the source is red ({p})", 1, "is demonstrated by nothing", {a: _scenario(a)}, [a], supported="V1, V2",
             test_text=diff_test.replace(f"`{p}`", "`something else`"))
    case("listed differences whose JUnit cases passed are green", 0, "JUnit verdict green", {a: _scenario(a)}, [a], supported="V1, V2",
         test_text=diff_test, junit_cases=passed)
    case("green JUnit run is green", 0, "JUnit verdict green", {a: _scenario(a)}, [a], junit_cases={a: True, "one supported irVersion makes the cross-version half a no-op()": True})

    # Equivalence-row kinds: a row whose kind cannot be true, or whose difference is demonstrated by nothing, is red.
    good_test = ("@TestFactory fun `x re-tagged as the newer irVersion`() = 1\n"
                 "@Test fun `capitalise then accrue on one hook differs between v1 and v2`() = 1\n")
    listed = {"kind": "listed-differences", "goldens": "re-tagged as the newer irVersion", "differences": {"d": "capitalise then accrue on one hook differs between v1 and v2"}}
    kind_cases = [
        ("listed-differences with its tests is clean", listed, good_test, None),
        ("an unknown kind is red", {**listed, "kind": "superset"}, good_test, "is not one of"),
        ("identical that lists a difference is red", {**listed, "kind": "identical"}, good_test, "cannot list differences"),
        ("listed-differences listing none is red", {**listed, "differences": {}}, good_test, "lists none"),
        ("a listed difference with no @Test is red", listed, "@TestFactory fun `x re-tagged as the newer irVersion`() = 1\n", "demonstrated by nothing"),
        ("a listed difference only in a comment is red", listed, good_test.split("\n")[0] + "\n// @Test fun `capitalise then accrue on one hook differs between v1 and v2`\n", "demonstrated by nothing"),
        ("identical with no differences and its factory is clean", {**listed, "kind": "identical", "differences": {}}, good_test, None),
    ]
    for label, row, text, want in kind_cases:
        got = row_findings((1, 2), row, text)
        good = (not got) if want is None else any(want in g for g in got)
        ok &= good
        print(f"  [{'ok' if good else 'WRONG'}] {label}: {got}")

    with tempfile.TemporaryDirectory() as tmp:
        root = pathlib.Path(tmp)
        _fixture(root, {a: _scenario(a), b: _scenario(b)}, [a])
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            got = run(root, None, enforce=False)
        good = got == 0 and "::warning::" in buf.getvalue() and "not listed" in buf.getvalue()
        ok &= good
        print(f"  [{'ok' if good else 'WRONG'}] advisory mode prints the finding and exits 0")
    with tempfile.TemporaryDirectory() as tmp:
        root = pathlib.Path(tmp)
        _fixture(root, {}, [])
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            got = run(root, None, enforce=False)
        good = got == 1 and "no golden scenario found" in buf.getvalue()
        ok &= good
        print(f"  [{'ok' if good else 'WRONG'}] an empty golden set is red even in advisory mode")

    print("self-test " + ("PASS" if ok else "FAIL"))
    return 0 if ok else 1


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--root", default=".")
    ap.add_argument("--junit-xml", help="directory holding the openbank-libs-testing JUnit XML reports")
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    junit = pathlib.Path(args.junit_xml) if args.junit_xml else None
    if junit is not None and not junit.is_dir():
        print(f"::error::{junit} is not a directory — the JVM half produced no report; refusing to report a pass")
        return 1
    return run(pathlib.Path(args.root).resolve(), junit, args.enforce)


if __name__ == "__main__":
    sys.exit(main())
