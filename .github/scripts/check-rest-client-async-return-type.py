#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# A REST client interface method returning `CompletableFuture<T>` runs BLOCKING under the Quarkus
# reactive REST client, and on a Vert.x event loop it throws `BlockingNotAllowedException` (issue
# #18155, root cause found on #18608).
#
# THE MECHANISM
#   quarkus-rest-client decides "async or blocking" per method by the return type's NAME: only
#   `java.util.concurrent.CompletionStage`, `io.smallrye.mutiny.Uni` and `Multi` are async.
#   `CompletableFuture` implements CompletionStage but is a different name, so the generated stub
#   performs a blocking call and wraps the finished value. From a worker thread that merely blocks;
#   from the event loop (every `VertxContextSupport.subscribeAndAwait { ... }` activity bridge in
#   this fleet) it throws `BlockingNotAllowedException` with a NULL message. Every adapter here
#   catches `Exception` around the call and returns null/empty, so the failure is a quiet
#   "Prometheus query failed for '...': null" warning and a signal that reads 0.0 — a detector that
#   looks healthy and has never seen a sample.
#
# WHAT IS AND IS NOT A FINDING
#   flagged   a method returning `CompletableFuture<...>` declared inside an `interface` that is a
#             REST client: annotated `@RegisterRestClient`, or carrying a JAX-RS verb annotation
#             (@GET/@POST/@PUT/@DELETE/@PATCH/@HEAD/@OPTIONS) on any of its methods
#   allowed   CompletionStage / Uni / Multi / a plain (blocking-by-design) type
#   allowed   a `class` (an inbound resource — the server side handles CompletableFuture itself)
#   allowed   an interface with no JAX-RS verb and no @RegisterRestClient (not a REST client)
#   Comments and string literals are blanked before scanning, so prose naming the shape is inert.
#
# RATCHET
#   BASELINE holds "<service>|<Interface>|<method>" keys. A NEW occurrence fails; a baseline entry
#   that no longer occurs fails too ("stale — remove it"), so the list cannot rot either way.
#
# EXIT CODES
#   0  no new occurrences, no stale baseline entries
#   1  a new occurrence, or a stale baseline entry
#   2  the check could not run, or the self-test failed. Never conflated with 0.
#
# Run:  python3 .github/scripts/check-rest-client-async-return-type.py [--root .] [--self-test]

import argparse
import pathlib
import re
import sys

import gatelib

# control-liveness-sentinel's client is fixed by #18608. When that PR lands this key no longer
# occurs and the check reports it STALE: delete the entry in the same change (or the next one).
BASELINE: set[str] = {
    "openbank-control-liveness-sentinel|PrometheusRestClient|queryInstant",
    "openbank-control-liveness-sentinel|PrometheusRestClient|queryRange",
}

VERB_RE = re.compile(r"@(?:jakarta\.ws\.rs\.)?(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\b")
REGISTER_RE = re.compile(r"@(?:org\.eclipse\.microprofile\.rest\.client\.inject\.)?RegisterRestClient\b")
DECL_RE = re.compile(r"\b(interface|class|object)\s+([A-Za-z_]\w*)")
FUN_RE = re.compile(r"\bfun\s+(?:<[^>]*>\s*)?([A-Za-z_]\w*)\s*\(")
CF_RE = re.compile(r"\bCompletableFuture\s*<")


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


def scan_source(src: str, service: str, path: str):
    s = blank(src)
    for m in DECL_RE.finditer(s):
        if m.group(1) != "interface":
            continue
        brace = s.find("{", m.end())
        # a body-less interface: the next `{` belongs to a later declaration, not to it
        if brace < 0 or DECL_RE.search(s, m.end(), brace) or "fun " in s[m.end():brace]:
            continue
        end = match_close(s, brace, "{", "}")
        body = s[brace:end]
        # annotations directly above the declaration (up to the previous `}`/`;`/start)
        head_start = max(s.rfind("}", 0, m.start()), s.rfind(";", 0, m.start()), 0)
        head = s[head_start:m.start()]
        if not (REGISTER_RE.search(head) or VERB_RE.search(body)):
            continue
        for f in FUN_RE.finditer(body):
            paren = brace + f.end() - 1
            close = match_close(s, paren, "(", ")")
            tail = s[close + 1:end]
            rt = re.match(r"\s*:\s*([^\n=]+)", tail)
            if rt and CF_RE.search(rt.group(1)):
                line = s.count("\n", 0, brace + f.start()) + 1
                yield {
                    "key": f"{service}|{m.group(2)}|{f.group(1)}",
                    "file": path,
                    "line": line,
                    "method": f.group(1),
                    "type": rt.group(1).strip(),
                }


def scan(root: str):
    base = pathlib.Path(root)
    findings, walked = [], 0
    for p in sorted(base.glob("*/src/main/kotlin/**/*.kt")):
        if "/build/" in str(p):
            continue
        walked += 1
        raw = p.read_text(encoding="utf-8", errors="replace")
        if "interface" not in raw:
            continue
        rel = str(p.relative_to(base))
        findings.extend(scan_source(raw, rel.split("/")[0], rel))
    return findings, walked


SELF_TEST_SOURCE = '''
package com.openbank.demo

/** Prose: interface X { @GET fun prose(): CompletableFuture<String> } must stay inert. */
@Path("/api/v1")
interface VerbClient {
    @GET
    @Path("/a")
    fun flagVerb(@QueryParam("q") q: String): java.util.concurrent.CompletableFuture<String>

    @GET
    fun okStage(): CompletionStage<String>

    @POST
    fun okUni(): Uni<String>

    @GET
    fun okPlain(): String

    // @GET fun commentedOut(): CompletableFuture<String>
    @GET
    fun okLiteral(): String = "fun literal(): CompletableFuture<String>"
}

@RegisterRestClient(configKey = "x")
interface RegisteredClient {
    fun flagRegistered(): CompletableFuture<List<String>>
}

@Path("/api/v1/res")
class DemoResource {
    @GET
    fun okServerSide(): CompletableFuture<String> = TODO()
}

interface NotRest {
    fun okNonRest(): CompletableFuture<String>
}

interface Marker

@Path("/x")
class AfterMarker {
    @GET
    fun okAfterBodyless(): CompletableFuture<String> = TODO()
}
'''

SELF_TEST_FLAG = {"flagVerb", "flagRegistered"}
SELF_TEST_ALLOW = {"okStage", "okUni", "okPlain", "commentedOut", "okLiteral", "okServerSide",
                   "okNonRest", "prose", "literal", "okAfterBodyless"}


def self_test() -> int:
    found = {f["method"] for f in scan_source(SELF_TEST_SOURCE, "demo", "Demo.kt")}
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
    print(f"\nself-test: {failures} failure(s)")
    return 0 if failures == 0 else 2


def main() -> int:
    ap = argparse.ArgumentParser(description="REST client methods must not return CompletableFuture (#18155)")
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
            print(f"baselined {f['file']}:{f['line']} {f['method']}(): {f['type']}")
            continue
        rc = 1
        print(f"::error file={f['file']},line={f['line']}::REST client method {f['method']}() returns "
              f"{f['type']} — the Quarkus reactive client runs it BLOCKING and it throws "
              f"BlockingNotAllowedException on the event loop. Return java.util.concurrent.CompletionStage "
              f"(kotlinx `await()` still works) or Uni (#18155).")
    for stale in sorted(BASELINE - keys):
        rc = 1
        print(f"::error::baseline entry '{stale}' no longer occurs — it was fixed; remove it from BASELINE.")
    print(f"{len(findings)} finding(s), {len(BASELINE)} baseline key(s)")
    return rc


if __name__ == "__main__":
    sys.exit(main())
