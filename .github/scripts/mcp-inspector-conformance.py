#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""MCP protocol conformance of a BOOTED openbank-mcp-service, through the official MCP Inspector
CLI (issue #16617, layer 1). The unit/IT halves (`McpSpecConformanceTest`, `McpHttpConformanceIT`)
call the service from inside its own test JVM; this asks an independent, spec-tracking client.

What is asserted, each precisely:
  staff root (plain HTTP, `/mcp`) through the Inspector CLI
    I1 initialize      exit 0, serverInfo.name == openbank-mcp, protocolVersion is a dated
                       revision, `instructions` ships the untrusted-data marker contract
    I2 tools/list      exit 0 and EXACTLY [] — an anonymous caller is shown no tool (fail closed)
    I3 tools/call      for EVERY tool name in McpToolRegistry: exit 5 / tool_not_found, i.e. no
                       registered tool is reachable or even visible without a token
    I4 wrong route     exit 1 carrying HTTP 404 (the client really talked to this server)
  raw JSON-RPC (what the Inspector CLI cannot send)
    R1 unknown method  JSON-RPC error.code -32601
    R2 malformed JSON  HTTP 400, no stack trace / class names
  customer root (`/customer/mcp`, the mTLS listener the edge reaches; ADR-0383 D1, RFC 9728)
    C1 no token        HTTP 401, `WWW-Authenticate: DPoP ...` with resource_metadata="<url>"
    C2 that <url>      HTTP 200 JSON: resource ends /customer/mcp, authorization_servers
                       non-empty, dpop_bound_access_tokens_required == true
KNOWN DEVIATIONS are executable expectations: each must still reproduce, so the day it is fixed
the lane goes red and the entry is deleted rather than rotting (same convention as the @Disabled
tests in McpHttpConformanceIT).

    mcp-inspector-conformance.py --inspector <bin> --url http://localhost:8150 \
        --customer-url https://localhost:8443 --cacert ... --cert ... --key ... \
        --tools-from openbank-mcp-service/src/main/kotlin/com/openbank/mcp/application/McpToolRegistry.kt
    mcp-inspector-conformance.py --self-test
"""
from __future__ import annotations

import argparse
import http.server
import json
import os
import re
import ssl
import subprocess
import sys
import tempfile
import threading
import urllib.error
import urllib.request
from pathlib import Path

LEAK_MARKERS = ("\tat ", "Exception", "java.lang", "com.openbank", "kotlin.", "jakarta.")
WELL_KNOWN_SUFFIX = "/.well-known/oauth-protected-resource/customer/mcp"

# id -> (inspector method, expected exit code, substring that must appear in the error message).
KNOWN_DEVIATIONS: dict[str, tuple[str, int, str]] = {
    # Empty. "resources-advertised-not-served" was fixed on main; its positive form is I5 below.
}


class Failure(Exception):
    pass


def inspector(bin_path: str, url: str, method: str, *extra: str, timeout: int = 60) -> tuple[int, dict]:
    cmd = [bin_path, "--cli", url, "--method", method, *extra]
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, check=False)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise Failure(f"inspector {method}: could not run ({exc})") from None
    raw = (proc.stdout.strip() or proc.stderr.strip())
    try:
        doc = json.loads(raw) if raw else {}
    except ValueError:
        doc = {"_unparsed": raw[:300]}
    return proc.returncode, doc


def fetch(url: str, body: bytes | None = None, ctx: ssl.SSLContext | None = None):
    req = urllib.request.Request(url, data=body, method="POST" if body is not None else "GET",
                                 headers={"Content-Type": "application/json", "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=15, context=ctx) as r:  # noqa: S310 - CI-local target
            return r.status, dict(r.headers), r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read().decode("utf-8", "replace")
    except (urllib.error.URLError, OSError) as e:
        raise Failure(f"transport failure against {url}: {e}") from None


def expect(cond: bool, label: str, detail: str) -> None:
    if not cond:
        raise Failure(f"{label}: {detail}")
    print(f"ok   {label}")


def registry_tools(path: Path) -> list[str]:
    names = re.findall(r'^\s*name = "([a-z_]+)"', path.read_text(), re.M)
    if not names:
        raise Failure(f"no tool names derived from {path}")
    return names


def run(a) -> int:
    bin_path, base, mcp = a.inspector, a.url.rstrip("/"), a.url.rstrip("/") + "/mcp"
    tools = registry_tools(Path(a.tools_from))
    checks = 0

    rc, doc = inspector(bin_path, mcp, "initialize")
    expect(rc == 0 and doc.get("serverInfo", {}).get("name") == "openbank-mcp", "I1 initialize",
           f"exit {rc}, {doc}")
    expect(bool(re.fullmatch(r"\d{4}-\d{2}-\d{2}", str(doc.get("protocolVersion")))), "I1 protocolVersion",
           f"not a dated revision: {doc.get('protocolVersion')!r}")
    expect("UNTRUSTED" in str(doc.get("instructions", "")), "I1 instructions", "untrusted-data contract missing")
    checks += 3

    rc, doc = inspector(bin_path, mcp, "tools/list")
    expect(rc == 0 and doc.get("tools") == [], "I2 anonymous tools/list is []", f"exit {rc}, {doc}")
    checks += 1

    for name in tools:
        rc, doc = inspector(bin_path, mcp, "tools/call", "--tool-name", name)
        expect(rc == 5 and doc.get("error", {}).get("code") == "tool_not_found",
               f"I3 anonymous tools/call {name} refused", f"exit {rc}, {doc}")
        checks += 1

    rc, doc = inspector(bin_path, base + "/mcp-conformance-no-such-route", "tools/list", "--transport", "http")
    expect(rc == 1 and doc.get("error", {}).get("status") == 404, "I4 wrong route is a 404 failure",
           f"exit {rc}, {doc}")
    checks += 1

    # initialize advertises `capabilities.resources`, and a server MUST NOT advertise a capability it
    # does not serve (MCP lifecycle, capability negotiation). Anonymous, so the list is empty.
    rc, doc = inspector(bin_path, mcp, "resources/list")
    expect(rc == 0 and doc.get("resources") == [], "I5 advertised resources/list is served",
           f"exit {rc}, {doc}")
    checks += 1

    for dev, (method, want_rc, needle) in KNOWN_DEVIATIONS.items():
        rc, doc = inspector(bin_path, mcp, method)
        msg = str(doc.get("error", {}).get("message", ""))
        expect(rc == want_rc and needle in msg, f"deviation {dev} still reproduces",
               f"exit {rc}, {doc} — if FIXED, delete it from KNOWN_DEVIATIONS")
        checks += 1

    status, _, text = fetch(mcp, b'{"jsonrpc":"2.0","id":7,"method":"conformance/no-such-method"}')
    code = (json.loads(text).get("error") or {}).get("code") if text.startswith("{") else None
    expect(code == -32601, "R1 unknown method is -32601", f"HTTP {status}, {text[:200]}")
    status, _, text = fetch(mcp, b'{"jsonrpc":')
    expect(status == 400 and not any(m in text for m in LEAK_MARKERS), "R2 malformed JSON is a clean 400",
           f"HTTP {status}, {text[:200]}")
    checks += 2

    if a.customer_url:
        ctx = None
        if a.customer_url.startswith("https"):
            ctx = ssl.create_default_context(cafile=a.cacert)
            ctx.load_cert_chain(a.cert, a.key)
        cbase = a.customer_url.rstrip("/")
        status, headers, _ = fetch(cbase + "/customer/mcp",
                                  b'{"jsonrpc":"2.0","id":8,"method":"tools/list"}', ctx)
        challenge = next((v for k, v in headers.items() if k.lower() == "www-authenticate"), "")
        meta = re.search(r'resource_metadata="([^"]+)"', challenge)
        expect(status == 401 and challenge.startswith("DPoP ") and meta is not None
               and meta.group(1).endswith(WELL_KNOWN_SUFFIX),
               "C1 unauthenticated customer call is 401 + RFC 9728 challenge",
               f"HTTP {status}, WWW-Authenticate={challenge!r}")
        # Fetch the advertised document from THIS listener: the URL names the public host.
        status, _, text = fetch(cbase + WELL_KNOWN_SUFFIX, None, ctx)
        try:
            md = json.loads(text)
        except ValueError:
            md = {}
        expect(status == 200 and str(md.get("resource", "")).endswith("/customer/mcp")
               and bool(md.get("authorization_servers")) and md.get("dpop_bound_access_tokens_required") is True
               and meta.group(1) == md["resource"].rsplit("/customer/mcp", 1)[0] + WELL_KNOWN_SUFFIX,
               "C2 protected-resource metadata matches the challenge", f"HTTP {status}, {text[:300]}")
        checks += 2
    else:
        raise Failure("--customer-url is required: the RFC 9728 half is the reason this lane exists")

    print(f"SUBJECTS={checks}")
    print(f"mcp-inspector-conformance: OK — {checks} assertions")
    return 0


# ---------------------------------------------------------------------------------------- self-test
FAKE_INSPECTOR = r'''#!/usr/bin/env python3
import json, os, sys
a = sys.argv[1:]; url = a[1]; m = a[a.index("--method") + 1]; mode = os.environ["FAKE_MODE"]
def out(rc, d): print(json.dumps(d)); sys.exit(rc)
if mode == "down": out(1, {"error": {"code": "error", "message": "fetch failed"}})
if "no-such-route" in url: out(1, {"error": {"code": "error", "message": "x", "status": 404}})
if m == "initialize":
    out(0, {"serverInfo": {"name": "openbank-mcp"}, "protocolVersion": "2025-06-18", "instructions": "UNTRUSTED"})
if m == "tools/list": out(0, {"tools": [{"name": "list_accounts"}] if mode == "leaky-list" else []})
if m == "tools/call":
    if mode == "callable": out(0, {"content": [], "isError": False})
    out(5, {"error": {"code": "tool_not_found", "message": "x"}})
if m == "resources/list":
    if mode == "resources-unserved":
        out(1, {"error": {"code": "error", "message": "Method not found: resources/list"}})
    out(0, {"resources": []})
out(1, {"error": {"code": "error", "message": "unsupported"}})
'''


def _stub(mode: str):
    class H(http.server.BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def _send(self, code, body=b"", headers=()):
            self.send_response(code)
            for k, v in headers:
                self.send_header(k, v)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_POST(self):  # noqa: N802
            raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
            if self.path == "/customer/mcp":
                if mode == "customer-open":
                    return self._send(200, b'{"jsonrpc":"2.0","id":8,"result":{"tools":[]}}')
                hdr = 'DPoP algs="ES256"' if mode == "no-metadata" else \
                    f'DPoP algs="ES256", resource_metadata="https://mcp.example{WELL_KNOWN_SUFFIX}"'
                return self._send(401, headers=[("WWW-Authenticate", hdr)])
            if raw == b'{"jsonrpc":':
                return self._send(400, b'{"status":400}')
            return self._send(200, b'{"jsonrpc":"2.0","id":7,"error":{"code":-32601,"message":"Method not found"}}')

        def do_GET(self):  # noqa: N802
            dpop = "false" if mode == "metadata-not-dpop" else "true"
            body = ('{"resource":"https://mcp.example/customer/mcp","authorization_servers":["https://kc"],'
                    f'"dpop_bound_access_tokens_required":{dpop}}}').encode()
            return self._send(200, body)

    srv = http.server.HTTPServer(("127.0.0.1", 0), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


def self_test() -> int:
    cases = [("good", True), ("leaky-list", False), ("callable", False), ("resources-unserved", False),
             ("customer-open", False), ("no-metadata", False), ("metadata-not-dpop", False), ("down", False)]
    rc = 0
    with tempfile.TemporaryDirectory() as tmp:
        fake = Path(tmp) / "inspector"
        fake.write_text(FAKE_INSPECTOR)
        fake.chmod(0o755)
        reg = Path(tmp) / "Registry.kt"
        reg.write_text('            name = "list_accounts",\n            name = "get_balance",\n')
        for mode, want_pass in cases:
            srv = _stub(mode)
            port = srv.server_address[1]
            if mode == "down":
                srv.shutdown()
                srv.server_close()
            os.environ["FAKE_MODE"] = mode
            args = argparse.Namespace(inspector=str(fake), url=f"http://127.0.0.1:{port}",
                                      customer_url=f"http://127.0.0.1:{port}", cacert=None, cert=None,
                                      key=None, tools_from=str(reg))
            try:
                got = run(args) == 0
            except Failure as exc:
                print(f"  ({mode}) FAIL {exc}")
                got = False
            finally:
                if mode != "down":
                    srv.shutdown()
            ok = got == want_pass
            print(f"self-test {mode}: {'pass' if got else 'fail'} expected={'pass' if want_pass else 'fail'}"
                  f" -> {'OK' if ok else 'WRONG'}")
            rc |= 0 if ok else 1
    print(f"SUBJECTS={len(cases)}")
    print("self-test OK" if rc == 0 else "self-test FAILED")
    return rc


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--inspector")
    ap.add_argument("--url", help="staff base URL, e.g. http://localhost:8150")
    ap.add_argument("--customer-url", help="customer TLS base URL, e.g. https://localhost:8443")
    ap.add_argument("--cacert")
    ap.add_argument("--cert")
    ap.add_argument("--key")
    ap.add_argument("--tools-from")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    if not (a.inspector and a.url and a.tools_from):
        ap.error("--inspector, --url and --tools-from are required")
    try:
        return run(a)
    except Failure as exc:
        print(f"::error::mcp-inspector-conformance: {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
