#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""JSON-RPC body fuzzing of the MCP `tools/call` method (issue #16617, layer 5, wire half).

WHY NOT `schemathesis run`: the MCP endpoint is one POST route carrying JSON-RPC, so an OpenAPI
description of it says almost nothing schemathesis can generate from (one operation, one body
shape) and the invariant that matters is protocol-level, not HTTP-level. This uses the same
Hypothesis engine schemathesis runs on (pinned in requirements/schemathesis.txt, so no new
dependency) and asserts the protocol invariant directly:

  1. no request, however hostile, is answered 5xx;
  2. every 200/400 answer with a body is a JSON-RPC 2.0 envelope carrying exactly one of
     `result` / `error`, and an `error.code` is an integer;
  3. no answer leaks a stack trace or a class name;
  4. the server must actually answer: a transport failure is a FAILURE, never a skip.

Two phases: a NAMED corpus (NUL, lone surrogate, bidi override, >body-limit, nesting past the
parser limit, ...) that replays identically every run, then a seeded Hypothesis property run over
arbitrary JSON arguments and tool names (registry names mixed with arbitrary text).

    mcp-jsonrpc-fuzz.py --url http://localhost:8150/mcp --tools-from <McpToolRegistry.kt>
    mcp-jsonrpc-fuzz.py --self-test      # proves each invariant can go RED, against a stub server
"""
from __future__ import annotations

import argparse
import http.server
import json
import re
import sys
import threading
import urllib.error
import urllib.request
from pathlib import Path

LEAK_MARKERS = ("\tat ", "Exception", "java.lang", "com.openbank", "kotlin.", "jakarta.")
DEEP = 2_000            # Jackson's default nesting limit is 1000
OVER_LIMIT = 70 * 1024  # mcp-service max-body-size defaults to 64K


class Violation(Exception):
    pass


def envelope(method: str, params, rid=1) -> str:
    # ensure_ascii keeps lone surrogates / NUL as their escaped wire form (\ud800, \u0000)
    return json.dumps({"jsonrpc": "2.0", "id": rid, "method": method, "params": params}, ensure_ascii=True, allow_nan=False)


def call(name: str, arguments) -> str:
    return envelope("tools/call", {"name": name, "arguments": arguments})


def corpus(tool: str) -> list[tuple[str, str]]:
    deep_args = "{\"a\":" * DEEP + "1" + "}" * DEEP
    return [
        ("nul-in-argument", call(tool, {"accountId": "CZ65\u0000"})),
        ("nul-in-tool-name", call("list_\u0000accounts", {})),
        ("nul-in-id", envelope("tools/call", {"name": tool, "arguments": {}}, rid="a\u0000")),
        ("lone-surrogate", call(tool, {"accountId": "\ud800"})),
        ("bidi-override", call(tool, {"accountId": "CZ65‮0800"})),
        ("astral-and-combining", call(tool, {"q": "\U0001F4B8é‍"})),
        ("homoglyph-tool-name", call("list_аccounts", {})),
        ("over-body-limit", call(tool, {"accountId": "9" * OVER_LIMIT})),
        ("deep-nesting-over-parser-limit",
         '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"%s","arguments":%s}}' % (tool, deep_args)),
        ("arguments-not-object", call(tool, ["a", 1])),
        ("arguments-null", call(tool, None)),
        ("name-missing", envelope("tools/call", {"arguments": {}})),
        ("params-string", envelope("tools/call", "x")),
        ("id-object", envelope("tools/call", {"name": tool, "arguments": {}}, rid={"a": 1})),
        ("huge-integer", call(tool, {"limit": 10 ** 400})),
        ("unknown-method", envelope("tools/\u0000call", {})),
    ]


JACKSON_MAX_DEPTH = 1_000  # StreamReadConstraints default; deeper is unparseable for the server


def _depth(text: str) -> int:
    depth = peak = 0
    in_str = esc = False
    for ch in text:
        if in_str:
            esc, in_str = (False, in_str) if esc else (ch == "\\", ch != '"')
        elif ch == '"':
            in_str = True
        elif ch in "[{":
            depth += 1
            peak = max(peak, depth)
        elif ch in "]}":
            depth -= 1
    return peak


def parseable(request: str) -> bool:
    """True when the SERVER's parser (Jackson) can read the request, not merely Python's."""
    if _depth(request) > JACKSON_MAX_DEPTH:
        return False
    try:
        json.loads(request)
        return True
    except (ValueError, RecursionError):
        return False


def check(label: str, status: int, body: bytes, request: str = "{}") -> bool:
    """Raises on a violation; returns True when the answer was a JSON-RPC envelope."""
    if status >= 500:
        raise Violation(f"{label}: HTTP {status} (no input may produce a 5xx)")
    text = body.decode("utf-8", errors="replace")
    for marker in LEAK_MARKERS:
        if marker in text:
            raise Violation(f"{label}: response leaks internals ({marker!r})")
    if status in (200, 400) and text.strip():
        try:
            doc = json.loads(text)
        except ValueError as exc:
            raise Violation(f"{label}: HTTP {status} body is not JSON ({exc})") from None
        if status == 400 and not parseable(request) and isinstance(doc, dict) and doc.get("status") == 400:
            # KNOWN DEVIATION (#16629, McpHttpConformanceIT "malformed JSON is answered with a JSON-RPC
            # parse error"): a body Jackson cannot parse is refused by the fleet error mapper before the
            # endpoint runs, so it is a clean 400 but not a -32700 envelope. Tolerated ONLY for requests
            # that really are unparseable; a parseable request must still get a JSON-RPC envelope.
            return False
        if not isinstance(doc, dict) or doc.get("jsonrpc") != "2.0":
            raise Violation(f"{label}: HTTP {status} body is not a JSON-RPC 2.0 envelope"
                            f" (request {request[:200]!r}, response {text[:200]!r})")
        if ("result" in doc) == ("error" in doc):
            raise Violation(f"{label}: envelope must carry exactly one of result/error")
        if "error" in doc and not isinstance((doc["error"] or {}).get("code"), int):
            raise Violation(f"{label}: error.code is not an integer")
        return True
    return False


def post(url: str, body: str, timeout: float) -> tuple[int, bytes]:
    req = urllib.request.Request(url, data=body.encode("utf-8"), method="POST",
                                 headers={"Content-Type": "application/json", "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:  # noqa: S310 - URL is the CI's own
            return resp.status, resp.read()
    except urllib.error.HTTPError as err:
        return err.code, err.read()
    except (urllib.error.URLError, OSError) as err:
        raise Violation(f"transport failure against {url}: {err} — the target did not answer") from None


def registry_tools(path: Path) -> list[str]:
    names = re.findall(r'^\s*name = "([a-z_]+)"', path.read_text(), re.M)
    if not names:
        raise SystemExit(f"no tool names derived from {path} — refusing to fuzz with an empty registry")
    return names


def run(url: str, tools: list[str], max_examples: int, timeout: float, prop_phase: bool = True) -> int:
    sent = 0
    envelopes = {"n": 0}
    for label, body in corpus(tools[0]):
        status, resp = post(url, body, timeout)
        envelopes["n"] += check(label, status, resp, body)
        sent += 1
        print(f"corpus {label}: HTTP {status}")

    counter = {"n": 0}
    failures: list[str] = []
    if prop_phase:
        failures = _property_phase(url, tools, max_examples, timeout, counter, envelopes)
    sent += counter["n"]
    print(f"SUBJECTS={sent}")
    if failures:
        for f in failures:
            print(f"::error::mcp-jsonrpc-fuzz: {f}")
        return 1
    if prop_phase and counter["n"] == 0:
        print("::error::mcp-jsonrpc-fuzz: property phase sent no request")
        return 1
    # A wrong URL answering 404/405 to everything violates none of the invariants above and would
    # read as a clean run. Most generated calls are well-formed JSON-RPC, so a real MCP endpoint
    # answers the large majority with an envelope; demand at least half.
    if envelopes["n"] * 2 < sent:
        print(f"::error::mcp-jsonrpc-fuzz: only {envelopes['n']}/{sent} answers were JSON-RPC envelopes"
              " — the target is not the MCP endpoint, so this run is not evidence about it")
        return 1
    print(f"mcp-jsonrpc-fuzz: OK — {sent} requests ({envelopes['n']} JSON-RPC envelopes), no 5xx,"
          " every envelope well-formed")
    return 0


def _property_phase(url, tools, max_examples, timeout, counter, envelopes) -> list[str]:
    # Imported here: the corpus phase and --self-test need only the standard library, so the
    # falsifiability gate runs in the plain gate shard; the CI lane installs the pinned Hypothesis.
    from hypothesis import HealthCheck, given, seed, settings
    from hypothesis import strategies as st

    json_values = st.recursive(
        st.none() | st.booleans() | st.integers() | st.floats(allow_nan=False, allow_infinity=False) | st.text(),
        lambda kids: st.lists(kids, max_size=5) | st.dictionaries(st.text(max_size=12), kids, max_size=5),
        max_leaves=40,
    )
    names = st.sampled_from(tools) | st.text(max_size=40)

    @seed(16617)
    @settings(max_examples=max_examples, deadline=None, database=None,
              suppress_health_check=list(HealthCheck))
    @given(name=names, arguments=st.dictionaries(st.text(max_size=20), json_values, max_size=6))
    def prop(name, arguments):
        counter["n"] += 1
        body = call(name, arguments)
        status, resp = post(url, body, timeout)
        envelopes["n"] += check(f"property name={name!r}", status, resp, body)

    try:
        prop()
    except Violation as exc:
        return [str(exc)]
    return []


# ---------------------------------------------------------------------------------------- self-test
def _stub(mode: str) -> http.server.HTTPServer:
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def do_POST(self):  # noqa: N802
            raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
            if mode == "500-on-nul" and b"\\u0000" in raw:
                return self._send(500, b'{"error":"boom"}')
            if mode == "leak":
                return self._send(400, b'{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"java.lang.NPE"}}')
            if mode == "wrong-endpoint":
                return self._send(405, b"")
            if mode == "fleet-400-on-parseable":
                return self._send(400, b'{"status":400,"code":"HTTP_400"}')
            if mode == "not-jsonrpc":
                return self._send(200, b'{"ok":true}')
            if len(raw) > 64 * 1024:
                return self._send(413, b"")
            try:
                json.loads(raw)
            except (ValueError, RecursionError):
                return self._send(400, b'{"status":400,"code":"HTTP_400"}')
            return self._send(200, b'{"jsonrpc":"2.0","id":1,"result":{"isError":true,"content":[]}}')

        def _send(self, code, body):
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    srv = http.server.HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


def self_test() -> int:
    cases = [("good", 0), ("500-on-nul", 1), ("leak", 1), ("not-jsonrpc", 1),
             ("fleet-400-on-parseable", 1), ("wrong-endpoint", 1), ("down", 1)]
    rc = 0
    for mode, want in cases:
        if mode == "down":
            srv = _stub("good")
            url = f"http://127.0.0.1:{srv.server_address[1]}/mcp"
            srv.shutdown()
            srv.server_close()
        else:
            srv = _stub(mode)
            url = f"http://127.0.0.1:{srv.server_address[1]}/mcp"
        try:
            got = run(url, ["list_accounts"], 0, 5.0, prop_phase=False)
        except Violation as exc:
            print(f"  ({mode}) {exc}")
            got = 1
        finally:
            if mode != "down":
                srv.shutdown()
        ok = (got == 0) == (want == 0)
        print(f"self-test {mode}: exit={got} expected={'pass' if want == 0 else 'fail'} -> {'OK' if ok else 'WRONG'}")
        rc |= 0 if ok else 1
    print(f"SUBJECTS={len(cases)}")
    print("self-test OK" if rc == 0 else "self-test FAILED")
    return rc


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--url")
    ap.add_argument("--tools-from", type=Path)
    ap.add_argument("--max-examples", type=int, default=200)
    ap.add_argument("--timeout", type=float, default=10.0)
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    if not a.url or not a.tools_from:
        ap.error("--url and --tools-from are required")
    try:
        return run(a.url, registry_tools(a.tools_from), a.max_examples, a.timeout)
    except Violation as exc:
        print(f"::error::mcp-jsonrpc-fuzz: {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
