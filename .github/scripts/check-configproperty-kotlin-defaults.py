#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""A Kotlin default value on a @ConfigProperty constructor parameter silently discards the config.

WHAT HAPPENS

A Kotlin constructor parameter with a default value generates a synthetic constructor. Arc
instantiates the bean through it, and every `@ConfigProperty` on that constructor is then never
consulted: the bean exists, injection reports success, and every field holds its Kotlin fallback.

Measured 2026-08-02 in the sandbox. The lending pod carried `LENDING_INTAKE_ENABLED=true` and the
endpoint answered:

    403 {"error":"customer self-service intake is disabled"}

Nothing about `CustomerIntakeConfig` had ever been configured — not the caller principal, not the
price, not the amount bounds. The whole ADR-0211 customer application path was dead from the day it
shipped, and its 403 was indistinguishable from someone having switched it off on purpose.

ONE DEFAULT IS ENOUGH, which is the part worth encoding. `CustomerIntakeConfig` had ten defaulted
parameters, so "all of them" was an available and wrong explanation. `OriginationConfigInjectionTest`
was written against a bean with exactly ONE (`lending.origination.auto-approve`) and failed the same
way, so the rule is per-parameter, not per-class.

WHY THIS IS WORTH A GATE RATHER THAN A FIXED-UP BEAN

The same shape guarded two security flags: `openbank.ml.require-signature` (fraud model) and
`mcp.obo.enabled`. Both default false, both unturnable-on. A flag that cannot be enabled is worse
than one that is disabled, because the operator who enables it stops looking.

None of this is visible to a unit test that constructs the bean by hand — which is how these are
normally tested, and which passed throughout — nor to any startup check, because there is no error.
The only signals are a live probe or this comparison.

SCOPE, refined 2026-12-02: javap on origin/main shows that with an `@Inject` constructor, Kotlin's
default-arguments constructor is ACC_SYNTHETIC, carries no annotations, and Arc never uses it. The
hazard is narrower: with NO `@Inject` constructor and EVERY parameter defaulted, Kotlin emits a
PUBLIC no-arg constructor that Arc can pick. Only that shape is flagged.

SCOPE: constructor parameters. A `@ConfigProperty` on a FIELD (`@Inject lateinit var`) is a
different mechanism and is not affected.
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys

REPO = pathlib.Path(__file__).resolve().parents[2]
BASELINE = pathlib.Path(__file__).with_name("configproperty-kotlin-defaults-baseline.txt")

# A tokenizer, not a regex: two regex versions each leaked. The first missed a parameter on the
# annotation's own line, and a type with a comma (#17992's `Optional<Int> = Optional.empty()`). The
# second flagged `@ConfigProperty(name = "a") val a: Int, val b: Int = 2`, a false positive on correct
# code. A gate that cries wolf about correct code is worse than none.
#
# For each @ConfigProperty (bare, or with an @param:/@field: use-site target):
#   1. Comments are blanked and string literals hollowed, so a `)`, `,` or `=` inside either is inert.
#      `defaultValue = ")"` is an ordinary string here.
#   2. The annotation's own arguments are skipped with balanced parentheses.
#   3. Only a CONSTRUCTOR parameter counts: the innermost bracket enclosing the annotation must be
#      `(`. A `{` means a class body, which is field injection, a different mechanism, never flagged.
#   4. Further annotations and modifiers are skipped, then ONE parameter is read up to the next
#      top-level `,` or `)`, tracking (), [], {}, <> and `->`. It is flagged only if it has a top-level
#      `=` that is not part of `==`, `!=`, `<=`, `>=`.
ANNOTATION = re.compile(r"@(?:param:|field:)?ConfigProperty\b")
OPENERS = {"(": ")", "[": "]", "{": "}"}


def mask(text: str) -> str:
    """Same length as [text]: comments become spaces, string/char literal contents become `_`."""
    out = list(text)
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith("//", i):
            while i < n and text[i] != "\n":
                out[i] = " "
                i += 1
        elif text.startswith("/*", i):
            depth = 0
            while i < n:
                if text.startswith("/*", i):
                    depth += 1
                    out[i] = out[i + 1] = " "
                    i += 2
                elif text.startswith("*/", i):
                    depth -= 1
                    out[i] = out[i + 1] = " "
                    i += 2
                    if depth == 0:
                        break
                else:
                    if text[i] != "\n":
                        out[i] = " "
                    i += 1
        elif text.startswith('"""', i):
            i += 3
            while i < n and not text.startswith('"""', i):
                if text[i] != "\n":
                    out[i] = "_"
                i += 1
            i += 3
        elif c in "\"'":
            i += 1
            while i < n and text[i] != c and text[i] != "\n":
                if text[i] == "\\" and i + 1 < n:
                    out[i] = out[i + 1] = "_"
                    i += 2
                    continue
                out[i] = "_"
                i += 1
            i += 1
        else:
            i += 1
    return "".join(out)


def _balanced_end(code: str, i: int) -> int:
    """[i] is an opening bracket; return the index just past its match (or len)."""
    stack = [OPENERS[code[i]]]
    i += 1
    while i < len(code) and stack:
        ch = code[i]
        if ch in OPENERS:
            stack.append(OPENERS[ch])
        elif ch == stack[-1]:
            stack.pop()
        i += 1
    return i


def _enclosing_open(code: str, pos: int) -> int:
    """Index of the innermost unmatched `(` before [pos], or -1 when that bracket is not `(`."""
    closing = {")": "(", "]": "[", "}": "{"}
    pending: list[str] = []
    i = pos - 1
    while i >= 0:
        ch = code[i]
        if ch in closing:
            pending.append(closing[ch])
        elif ch in OPENERS:
            if pending and pending[-1] == ch:
                pending.pop()
            elif not pending:
                return i if ch == "(" else -1
        i -= 1
    return -1


def _enclosing_is_paren(code: str, pos: int) -> bool:
    return _enclosing_open(code, pos) >= 0


CLASS_HEADER = re.compile(r"\bclass\s+\w+\s*(?:<[^>{(]*>)?\s*$")
CTOR_KEYWORD = re.compile(r"\bconstructor\s*$")


def _constructor_kind(code: str, open_paren: int) -> str | None:
    """'inject' | 'plain' for a constructor parameter list at [open_paren]; None when not a constructor.

    `class X @Inject constructor(`, or a secondary `@Inject constructor(`, is 'inject'. A primary
    `class X(` or an un-annotated `constructor(` is 'plain'.
    """
    before = code[:open_paren]
    if CLASS_HEADER.search(before):
        return "plain"
    if CTOR_KEYWORD.search(before):
        # The modifiers and annotations of this constructor: back to the previous statement boundary.
        head = before[: CTOR_KEYWORD.search(before).start()]
        cut = max(head.rfind(";"), head.rfind("{"), head.rfind("}"))
        segment = head[cut + 1 :]
        # A primary constructor's annotations sit after the class name on the same declaration.
        return "inject" if re.search(r"@(?:\w+\.)*Inject\b", segment) else "plain"
    return None


def _all_parameters_defaulted(code: str, open_paren: int) -> bool:
    """Every parameter of the list opened at [open_paren] carries a top-level default."""
    end = _balanced_end(code, open_paren) - 1
    body = code[open_paren + 1 : end]
    params, depth, start = [], 0, 0
    for i, ch in enumerate(body):
        if body.startswith("->", i):
            continue
        if ch in "([{<":
            depth += 1
        elif ch in ")]}>" and depth > 0 and not (ch == ">" and i and body[i - 1] == "-"):
            depth -= 1
        elif ch == "," and depth == 0:
            params.append(body[start:i])
            start = i + 1
    params.append(body[start:])
    params = [p for p in params if p.strip()]
    return bool(params) and all(_top_level_default(p) >= 0 for p in params)


def _skip_annotations_and_space(code: str, i: int) -> int:
    while i < len(code):
        while i < len(code) and code[i].isspace():
            i += 1
        if i < len(code) and code[i] == "@":
            m = re.compile(r"@[\w:.]+").match(code, i)
            i = m.end() if m else i + 1
            while i < len(code) and code[i] in " \t":
                i += 1
            if i < len(code) and code[i] == "(":
                i = _balanced_end(code, i)
            continue
        return i
    return i


def _read_parameter(code: str, i: int) -> tuple[str, int]:
    """One parameter from [i] up to the next top-level `,` or `)`; returns (text, end)."""
    start = i
    stack: list[str] = []
    while i < len(code):
        ch = code[i]
        if code.startswith("->", i):
            i += 2
            continue
        if ch in OPENERS or ch == "<":
            stack.append(OPENERS.get(ch, ">"))
        elif stack and ch == stack[-1]:
            stack.pop()
        elif not stack and ch in ",)":
            break
        elif ch in ")]}" and stack:
            # Unbalanced `>` handling: a stray close of an outer bracket ends `<` contexts.
            while stack and stack[-1] == ">":
                stack.pop()
            if stack and ch == stack[-1]:
                stack.pop()
            elif not stack and ch == ")":
                break
        i += 1
    return code[start:i], i


def _top_level_default(param: str) -> int:
    """Index of a top-level assignment `=` in [param], or -1."""
    depth = 0
    for i, ch in enumerate(param):
        if param.startswith("->", i):
            continue
        if ch in "([{<":
            depth += 1
        elif ch in ")]}>" and depth > 0 and not (ch == ">" and i > 0 and param[i - 1] == "-"):
            depth -= 1
        elif ch == "=" and depth == 0:
            prev = param[i - 1] if i else ""
            nxt = param[i + 1] if i + 1 < len(param) else ""
            if prev not in "=!<>" and nxt != "=":
                return i
    return -1


def scan_text(text: str) -> list[tuple[int, str, str]]:
    code = mask(text)
    found: list[tuple[int, str, str]] = []
    for m in ANNOTATION.finditer(code):
        open_paren = _enclosing_open(code, m.start())
        if open_paren < 0:
            continue
        # The hazard is Kotlin's PUBLIC no-arg constructor, emitted only when every parameter has a
        # default, and chosen by Arc only when no constructor is @Inject. Verified with javap on
        # origin/main (2026-12-02): with `@Inject constructor(`, the default-args constructor is
        # ACC_SYNTHETIC, carries no annotations, and Arc never uses it, so the @ConfigProperty applies.
        kind = _constructor_kind(code, open_paren)
        if kind != "plain" or not _all_parameters_defaulted(code, open_paren):
            continue
        i = m.end()
        while i < len(code) and code[i] in " \t":
            i += 1
        if i < len(code) and code[i] == "(":
            i = _balanced_end(code, i)
        i = _skip_annotations_and_space(code, i)
        param, _ = _read_parameter(code, i)
        eq = _top_level_default(param)
        if eq < 0:
            continue
        name = re.findall(r"(\w+)\s*:", param[:eq])
        if not name:
            continue
        raw = text[i + eq + 1 : i + len(param)].strip()
        found.append((text[: m.start()].count("\n") + 1, name[0], raw))
    return found


def scan(root: pathlib.Path) -> list[tuple[str, int, str, str]]:
    findings: list[tuple[str, int, str, str]] = []
    for path in sorted(root.glob("openbank-*/src/main/kotlin/**/*.kt")):
        try:
            text = path.read_text(errors="ignore")
        except OSError:
            continue
        if "ConfigProperty" not in text:
            continue
        for line, name, default in scan_text(text):
            findings.append((str(path.relative_to(root)), line, name, default))
    return findings


def self_test() -> int:
    """Feed it both the shape it must flag and the shapes it must not.

    A checker that has only seen a clean tree is unfalsified — and here the near-misses matter as
    much as the hit, because the annotation legitimately carries its OWN `defaultValue`, which must
    never be confused with a Kotlin default.
    """
    import tempfile

    cases = [
        (
            "defaulted parameter — MUST flag",
            """
            @ApplicationScoped
            class C(
                @param:ConfigProperty(name = "a.b", defaultValue = "false")
                val enabled: Boolean = false,
            )
            """,
            1,
        ),
        (
            "annotation defaultValue, no Kotlin default — must NOT flag",
            """
            @ApplicationScoped
            class C(
                @param:ConfigProperty(name = "a.b", defaultValue = "false")
                val enabled: Boolean,
            )
            """,
            0,
        ),
        (
            "private defaulted parameter — MUST flag",
            """
            class C(
                @ConfigProperty(name = "a.b", defaultValue = "false")
                private val flag: Boolean = false,
            )
            """,
            1,
        ),
        (
            "field injection with a default — must NOT flag (different mechanism)",
            """
            class C {
                @ConfigProperty(name = "a.b")
                lateinit var v: String
                val other: Boolean = false
            }
            """,
            0,
        ),
        (
            "annotation on the SAME line as an Optional parameter with a default — MUST flag",
            """
            class S(
                @ConfigProperty(name = "a.acks") val acks: Optional<Int> = Optional.empty(),
            )
            """,
            1,
        ),
        (
            "Optional parameter with a default on the next line — MUST flag",
            """
            class S(
                @ConfigProperty(name = "a.margin")
                val margin: Optional<Long> = Optional.empty(),
            )
            """,
            1,
        ),
        (
            "nullable parameter defaulted to null — MUST flag",
            """
            class S(
                @param:ConfigProperty(name = "a.host") val host: String? = null,
            )
            """,
            1,
        ),
        (
            "generic type with a comma and a default — MUST flag",
            """
            class S(
                @ConfigProperty(name = "a.map")
                val map: Map<String, Int> = emptyMap(),
            )
            """,
            1,
        ),
        (
            "same-line annotation, Optional, NO default — must NOT flag",
            """
            class S(
                @ConfigProperty(name = "a.acks") val acks: Optional<Int>,
                @ConfigProperty(name = "a.b", defaultValue = "x") val b: String,
            )
            """,
            0,
        ),
        (
            "review 1: a following un-annotated param on the same line has the default — must NOT flag",
            """
            class S(@ConfigProperty(name = "a") val a: Int, val b: Int = 2)
            """,
            0,
        ),
        (
            "review 1b: the annotated param defaulted, same line as a defaulted sibling — MUST flag",
            """
            class S(val b: Int = 1, @ConfigProperty(name = "a") val a: Int = 2)
            """,
            1,
        ),
        (
            "review 2: a `)` inside the annotation's string argument — MUST flag",
            """
            class S(
                @ConfigProperty(name = "a", defaultValue = ")") val a: String = ")",
            )
            """,
            1,
        ),
        (
            "review 2b: a `)` and `=` inside the annotation's string, no Kotlin default — must NOT flag",
            """
            class S(
                @ConfigProperty(name = "a", defaultValue = "x=)") val a: String,
            )
            """,
            0,
        ),
        (
            "review 3: @field: use-site target on a ctor property with a default — MUST flag",
            """
            class S(
                @field:ConfigProperty(name = "a") val a: Boolean = false,
            )
            """,
            1,
        ),
        (
            "review 4: plain constructor parameter (no val/var) with a default — MUST flag",
            """
            class S(
                @ConfigProperty(name = "a") enabled: Boolean = false,
            ) { val on = enabled }
            """,
            1,
        ),
        (
            "review 5: a commented-out annotated default — must NOT flag",
            """
            class S(
                // @ConfigProperty(name = "a") val a: Boolean = false,
                /* @ConfigProperty(name = "b") val b: Int = 1, */
                @ConfigProperty(name = "c") val c: Boolean,
            )
            """,
            0,
        ),
        (
            "review 6: blank lines, a comment and a second annotation before a defaulted param — MUST flag",
            """
            class S(
                @ConfigProperty(name = "a")

                // why this exists
                @Suppress("x")
                private val a: Map<String, List<Int>> = emptyMap(),
            )
            """,
            1,
        ),
        (
            "review 6b: a comparison and a lambda type in a param are not assignments — must NOT flag",
            """
            class S(
                @ConfigProperty(name = "a") val a: (Int) -> Boolean,
                @ConfigProperty(name = "b") val b: Map<String, Int>,
            )
            """,
            0,
        ),
        (
            "field with a default in a class body — must NOT flag (field injection)",
            """
            class S {
                @ConfigProperty(name = "a")
                var a: Int = 5
            }
            """,
            0,
        ),
        (
            "@Inject primary constructor, every param defaulted — must NOT flag (Arc uses it; javap)",
            """
            class S @Inject constructor(
                @ConfigProperty(name = "a") val a: Boolean = false,
            )
            """,
            0,
        ),
        (
            "@Inject on a SECONDARY constructor with defaults — must NOT flag",
            """
            class S(private val x: Int) {
                @Inject
                constructor(@ConfigProperty(name = "a") a: Boolean = false) : this(1)
            }
            """,
            0,
        ),
        (
            "no @Inject, but one parameter WITHOUT a default — must NOT flag (no public no-arg ctor)",
            """
            class S(
                @ConfigProperty(name = "a") val a: Boolean = false,
                val repo: Repo,
            )
            """,
            0,
        ),
        (
            "no @Inject and EVERY parameter defaulted — MUST flag (public no-arg ctor)",
            """
            @ApplicationScoped
            class S(
                @ConfigProperty(name = "a") val a: Boolean = false,
                val clock: Clock = Clock.systemUTC(),
            )
            """,
            1,
        ),
        (
            "un-annotated secondary constructor, every param defaulted — MUST flag",
            """
            class S(private val x: Int) {
                constructor(@ConfigProperty(name = "a") a: Boolean = false) : this(1)
            }
            """,
            1,
        ),
        (
            "ordinary property with a default, no annotation — must NOT flag",
            """
            class C(val enabled: Boolean = false)
            """,
            0,
        ),
    ]

    failures = 0
    for label, body, expected in cases:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            d = root / "openbank-demo/src/main/kotlin/com/demo"
            d.mkdir(parents=True)
            (d / "C.kt").write_text(body)
            got = len(scan(root))
            ok = got == expected
            failures += 0 if ok else 1
            print(f"  [{'ok' if ok else 'FAIL'}] {label}: found={got} expected={expected}")

    print("self-test:", "PASS" if failures == 0 else f"{failures} FAILED")
    return 1 if failures else 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()

    if args.self_test:
        return self_test()

    baseline = set()
    if BASELINE.exists():
        baseline = {
            line.strip()
            for line in BASELINE.read_text().splitlines()
            if line.strip() and not line.startswith("#")
        }

    all_found = scan(REPO)
    keys = {f"{path}::{name}" for path, _, name, _ in all_found}
    findings = [f for f in all_found if f"{f[0]}::{f[2]}" not in baseline]

    # A baseline entry that no longer exists is reported too. A stale declaration in either
    # direction is how a frozen list quietly becomes permanent.
    stale = sorted(baseline - keys)
    if stale:
        print("baseline entries that no longer match anything (delete them):\n")
        for s in stale:
            print(f"::error::{s} is baselined but was not found — the defect is gone, remove the line.")

    if findings:
        print("NEW @ConfigProperty constructor parameters carrying a Kotlin default value:\n")
        for path, line, name, default in findings:
            print(
                f"::error file={path},line={line}::'{name}' has the Kotlin default `= {default}`. "
                f"That generates a synthetic constructor, Arc builds the bean through it, and the "
                f"@ConfigProperty is never applied — the field silently keeps this value whatever "
                f"the environment says. Delete the ` = {default}` and rely on the annotation's "
                f"defaultValue instead."
            )
        return 1
    if stale:
        return 1
    print(f"@ConfigProperty Kotlin-default check: OK ({len(baseline)} baselined, 0 new)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
