#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""A `catch (IOException)` around a Jackson 3 parse does not catch the parse failure.

WHY THIS EXISTS
---------------
Jackson 2's `JsonProcessingException` extended `IOException`, so code that parsed with
`readValue`/`readTree` and caught `IOException` also caught malformed JSON. Jackson 3
(`tools.jackson`) made `JacksonException` unchecked: it extends `RuntimeException`, not
`IOException`. The same `try`/`catch` still compiles and still reads as handled, while a
malformed body now escapes as a raw parser exception instead of the domain error the catch
was written to raise. Nothing fails at build time; the handler is simply never reached.

THE RULE
--------
In `src/main` Kotlin that imports `tools.jackson`, a `try` block that calls `readValue`,
`readTree` or `treeToValue` and has a `catch (... : IOException)` must also catch
`JacksonException` (or a supertype: `RuntimeException`, `Exception`, `Throwable`).

It is a text heuristic over brace-matched `try` blocks. It does not follow a parse made in a
called function; it catches the shape the Jackson 3 port actually left behind.

Usage:  check-jackson3-ioexception-catch.py [--root DIR] [--enforce] [--self-test]
"""
from __future__ import annotations

import argparse
import pathlib
import re
import sys
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import gatelib  # noqa: E402

PARSE = re.compile(r"\.(readValue|readTree|treeToValue)\b")
TRY = re.compile(r"\btry\s*\{")
CATCH = re.compile(r"\s*catch\s*\(\s*\w+\s*:\s*([\w.]+)\s*\)\s*\{")
COVERING = {"JacksonException", "RuntimeException", "Exception", "Throwable"}


def block_end(text: str, open_brace: int) -> int:
    """Index just past the brace matching `text[open_brace]` (strings/comments not special-cased)."""
    depth = 0
    for i in range(open_brace, len(text)):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return i + 1
    return len(text)


def strip_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", lambda m: re.sub(r"[^\n]", " ", m.group(0)), text, flags=re.S)
    return re.sub(r"//[^\n]*", "", text)


def findings_in(path: pathlib.Path, rel: str) -> list[str]:
    raw = gatelib.read_text(path)
    if "tools.jackson" not in raw:
        return []
    text = strip_comments(raw)
    out: list[str] = []
    for m in TRY.finditer(text):
        body_end = block_end(text, m.end() - 1)
        if not PARSE.search(text, m.end(), body_end):
            continue
        caught: list[str] = []
        pos = body_end
        while c := CATCH.match(text, pos):
            caught.append(c.group(1).rsplit(".", 1)[-1])
            pos = block_end(text, c.end() - 1)
        if "IOException" in caught and not COVERING & set(caught):
            line = text.count("\n", 0, m.start()) + 1
            out.append(
                f"::error file={rel},line={line}::try block parses with Jackson 3 and catches "
                "IOException but not JacksonException. Jackson 3 parse failures are unchecked and "
                "no longer IOExceptions, so a malformed body escapes this handler. Add "
                "`catch (e: JacksonException)` with the same handling."
            )
    return out


def analyse(root: pathlib.Path) -> tuple[list[str], int]:
    findings: list[str] = []
    files = sorted(p for p in root.glob("*/src/main/**/*.kt") if p.is_file())
    for path in files:
        findings += findings_in(path, str(path.relative_to(root)))
    return findings, len(files)


def self_test() -> int:
    bad = (
        "import tools.jackson.databind.ObjectMapper\nimport java.io.IOException\n"
        "fun f(m: ObjectMapper, s: String) = try {\n    m.readTree(s)\n} catch (e: IOException) {\n"
        "    throw IllegalStateException(\"x\")\n}\n"
    )
    cases = {
        "IOException-only catch around readTree": (bad, 1),
        "JacksonException added beside IOException": (bad + "fun g(m: ObjectMapper, s: String) = try {\n    m.readValue(s, String::class.java)\n"
                                   "} catch (e: IOException) {\n    null\n} catch (e: JacksonException) {\n    null\n}\n", 1),
        "Exception catch covers it": (bad.replace("IOException) {", "Exception) {"), 0),
        "no parse in try": (bad.replace("m.readTree(s)", "m.toString()"), 0),
        "Jackson 2 file is out of scope": (bad.replace("tools.jackson", "com.fasterxml.jackson"), 0),
        "commented-out parse is not a parse": (bad.replace("m.readTree(s)", "// m.readTree(s)"), 0),
    }
    failures = []
    for label, (src, want) in cases.items():
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp) / "openbank-x-service/src/main/kotlin/F.kt"
            p.parent.mkdir(parents=True)
            p.write_text(src, encoding="utf-8")
            got = len(analyse(pathlib.Path(tmp))[0])
            if got != want:
                failures.append(f"{label}: {got} findings, expected {want}")
    if failures:
        for f in failures:
            print(f"self-test FAIL: {f}")
        return 1
    print(f"self-test OK: {len(cases)} cases — IOException-only catch around a Jackson 3 parse flagged; "
          "JacksonException/Exception catches, parse-free tries, Jackson 2 files and comments accepted")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--self-test", action="store_true", help="verify the check can fail")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    findings, files = analyse(pathlib.Path(args.root))
    for line in findings:
        print(line if args.enforce else line.replace("::error", "::warning", 1))
    print(f"[jackson3-ioexception-catch] {files} src/main Kotlin files examined, {len(findings)} findings")
    gatelib.subjects(files, "src/main Kotlin files examined")
    return 1 if findings and args.enforce else 0


if __name__ == "__main__":
    sys.exit(main())
