#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# `@Authorize` on a CLASS (or object/interface/companion) is a wiring fault: the interceptor
# binding has no per-method action to decide on, so since #20413 the interceptor REFUSES every
# call the class covers whose method carries no annotation of its own — a fail-closed 503 for
# the whole resource once AUTHZ_ENFORCE is true (issue #20379, "no static gate yet").
#
# THE MECHANISM
#   Authorize.kt's kdoc: "Annotate METHODS. CLASS is a permitted target only because the
#   interceptor itself must carry the binding." The annotation declares both targets so the
#   compiler cannot reject the interceptor's own class-level use — which means nothing else
#   rejects an accidental class-level use on a bean either. This gate is that rejection, at PR
#   time instead of at first request.
#
# WHAT IS AND IS NOT A FINDING
#   flagged   `@Authorize` whose next declaration keyword (after any annotation arguments,
#             stacked annotations and modifiers) is `class`, `object` or `interface`
#   allowed   `@Authorize` on `fun`, `val`, `var`, `constructor`
#   allowed   the interceptor binding carrier itself (EXEMPT below)
#   allowed   prose in comments and string literals (both blanked before scanning)
#   skipped   an annotation whose next token is none of the above — conservative: an
#             unrecognised shape is not a finding, so the gate never invents one
#
# BASELINE
#   Empty and must stay empty: the fleet has zero class-level uses today. A new occurrence
#   fails; a baseline entry that no longer occurs fails too, so the list cannot be seeded
#   quietly and cannot rot.
#
# EXIT CODES
#   0  no findings, no stale baseline entries
#   1  a finding, or a stale baseline entry
#   2  the check could not run, or the self-test failed. Never conflated with 0.
#
# Run:  python3 .github/scripts/check-no-class-level-authorize.py [--root .] [--self-test]

import argparse
import pathlib
import re
import sys

import gatelib

BASELINE: set[str] = set()

# The interceptor binding carrier — the ONE class-level use the mechanism requires.
EXEMPT: tuple[str, ...] = (
    "openbank-libs-runtime/src/main/kotlin/com/openbank/libs/authz/AuthorizeInterceptor.kt",
)

AUTHORIZE_RE = re.compile(r"@(?:[A-Za-z_][\w.]*\.)?Authorize\b")
STACKED_ANNO_RE = re.compile(r"@[A-Za-z_][\w.]*(?:\s*:\s*[A-Za-z_]\w*)?")
KEYWORD_RE = re.compile(r"[A-Za-z_]\w*")
CLASS_LIKE = {"class", "object", "interface"}
MEMBER_LIKE = {"fun", "val", "var", "constructor"}
MODIFIERS = {
    "public", "internal", "private", "protected", "abstract", "open", "sealed", "data",
    "inner", "annotation", "companion", "suspend", "inline", "value", "expect", "actual",
    "external", "tailrec", "operator", "infix", "const", "lateinit", "override", "vararg",
    "noinline", "crossinline", "reified", "out", "in",
}


def blank(src: str) -> str:
    """Blank comments (nesting block comments) and string literals, preserving offsets/newlines."""
    out = list(src)
    i, n = 0, len(src)

    def wipe(a, b):
        for k in range(a, b):
            if out[k] != "\n":
                out[k] = " "

    while i < n:
        if src.startswith("//", i):
            j = src.find("\n", i)
            j = n if j < 0 else j
            wipe(i, j)
            i = j
        elif src.startswith("/*", i):
            depth, j = 1, i + 2
            while j < n and depth:
                if src.startswith("/*", j):
                    depth, j = depth + 1, j + 2
                elif src.startswith("*/", j):
                    depth, j = depth - 1, j + 2
                else:
                    j += 1
            wipe(i, j)
            i = j
        elif src.startswith('"""', i):
            j = src.find('"""', i + 3)
            j = n if j < 0 else j + 3
            wipe(i + 3, max(i + 3, j - 3))
            i = j
        elif src[i] == '"':
            j = i + 1
            while j < n and src[j] != '"' and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            wipe(i + 1, min(j, n))
            i = j + 1
        else:
            i += 1
    return "".join(out)


def match_close(s: str, open_idx: int, o: str, c: str) -> int:
    depth = 0
    for k in range(open_idx, len(s)):
        if s[k] == o:
            depth += 1
        elif s[k] == c:
            depth -= 1
            if depth == 0:
                return k
    return len(s) - 1


def next_declaration(s: str, i: int) -> tuple[str, int] | None:
    """First declaration keyword after an annotation, and its offset.

    Skips the annotation's own argument list, stacked annotations and Kotlin modifiers.
    Returns None for any unrecognised shape — conservative: no invented findings.
    """
    n = len(s)
    while i < n:
        c = s[i]
        if c in " \t\r\n;,":
            i += 1
            continue
        if c == "(":
            i = match_close(s, i, "(", ")") + 1
            continue
        if c == "@":
            m = STACKED_ANNO_RE.match(s, i)
            if not m:
                return None
            i = m.end()
            continue
        m = KEYWORD_RE.match(s, i)
        if not m:
            return None
        w = m.group(0)
        if w in MODIFIERS:
            i = m.end()
            continue
        if w in CLASS_LIKE or w in MEMBER_LIKE:
            return w, m.start()
        return None
    return None


def scan_source(src: str, service: str, path: str):
    s = blank(src)
    for m in AUTHORIZE_RE.finditer(s):
        decl = next_declaration(s, m.end())
        if decl is None:
            continue
        kw, kw_pos = decl
        if kw not in CLASS_LIKE:
            continue
        name_m = KEYWORD_RE.search(s, kw_pos + len(kw))
        name = name_m.group(0) if name_m else "<unnamed>"
        line = s.count("\n", 0, m.start()) + 1
        yield {
            "key": f"{service}|{path}|{name}",
            "file": path,
            "line": line,
            "decl": name,
            "kind": kw,
        }


def scan(root: str):
    base = pathlib.Path(root)
    findings, walked = [], 0
    for p in sorted(base.glob("*/src/main/kotlin/**/*.kt")):
        if "/build/" in str(p):
            continue
        walked += 1
        rel = str(p.relative_to(base))
        if rel in EXEMPT:
            continue
        raw = p.read_text(encoding="utf-8", errors="replace")
        if "Authorize" not in raw:
            continue
        findings.extend(scan_source(raw, rel.split("/")[0], rel))
    return findings, walked


SELF_TEST_SOURCE = '''
package com.openbank.demo

/** Prose: a class-level @Authorize(action = "x") on class Prose must stay inert. */
@Authorize(action = "demo.classlevel")
class FlaggedResource {
    @Authorize(action = "demo.read")
    fun allowedMethod(): String = "fun literal: @Authorize class AlsoProse"

    // @Authorize class CommentedOut
    @Authorize(action = "demo.property")
    val allowedProperty: String = ""
}

@Authorize(action = "demo.object")
object FlaggedSingleton

@Authorize(
    action = "demo.multiline",
    attributes = ["time-of-day"],
)
class FlaggedMultiline

@Authorize(action = "demo.iface")
interface FlaggedInterface

@Authorize(action = "demo.companion")
companion object FlaggedCompanion

class CleanResource {
    @Authorize(action = "demo.write")
    fun methodLevel() {}

    @Suppress("unused")
    @Authorize(action = "demo.stacked")
    fun stackedAnnotations() {}

    @Authorize(action = "demo.ctor")
    constructor()
}
'''

SELF_TEST_FLAG = {"FlaggedResource", "FlaggedSingleton", "FlaggedMultiline", "FlaggedInterface",
                  "FlaggedCompanion"}
SELF_TEST_ALLOW = {"allowedMethod", "allowedProperty", "CleanResource", "CommentedOut", "Prose",
                   "AlsoProse", "methodLevel", "stackedAnnotations"}


def self_test() -> int:
    found = {f["decl"] for f in scan_source(SELF_TEST_SOURCE, "demo", "Demo.kt")}
    failures = 0
    for w in sorted(SELF_TEST_FLAG):
        ok = w in found
        print(f"{'pass' if ok else 'FAIL'}  must flag   {w}")
        failures += 0 if ok else 1
    for w in sorted(SELF_TEST_ALLOW):
        ok = w not in found
        print(f"{'pass' if ok else 'FAIL'}  must allow  {w}")
        failures += 0 if ok else 1
    extra = found - SELF_TEST_FLAG
    if extra:
        print(f"FAIL  unexpected findings {sorted(extra)}")
        failures += 1
    # The exempt carrier is the mechanism's own class-level use; losing it from EXEMPT would
    # turn the gate red on main the day it lands.
    if not any(rel.endswith("authz/AuthorizeInterceptor.kt") for rel in EXEMPT):
        print("FAIL  EXEMPT lost the interceptor binding carrier")
        failures += 1
    print(f"\nself-test: {failures} failure(s)")
    return 0 if failures == 0 else 2


def main() -> int:
    ap = argparse.ArgumentParser(
        description="@Authorize belongs on methods; a class-level use fail-closes the whole bean (#20379)")
    ap.add_argument("--root", default=".")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    if not pathlib.Path(args.root).is_dir():
        print(f"::error::--root {args.root} is not a directory — the check could not run. NOT a pass.")
        return 2

    findings, walked = scan(args.root)
    gatelib.subjects(walked, "non-test .kt files walked")
    rc = 0
    keys = {f["key"] for f in findings}
    for f in sorted(findings, key=lambda x: (x["file"], x["line"])):
        if f["key"] in BASELINE:
            print(f"baselined {f['file']}:{f['line']} {f['kind']} {f['decl']}")
            continue
        rc = 1
        print(f"::error file={f['file']},line={f['line']}::@Authorize on a {f['kind']} ({f['decl']}) has no "
              f"per-method action to decide on: since #20413 the interceptor REFUSES every call it covers "
              f"whose method carries no annotation of its own (fail-closed once AUTHZ_ENFORCE is true). "
              f"Move it to each endpoint method (#20379).")
    for stale in sorted(BASELINE - keys):
        rc = 1
        print(f"::error::baseline entry '{stale}' no longer occurs — it was fixed; remove it from BASELINE.")
    print(f"{len(findings)} finding(s), {len(BASELINE)} baseline key(s)")
    return rc


if __name__ == "__main__":
    sys.exit(main())
