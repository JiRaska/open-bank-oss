"""HTTP-contract tests for the document renderer sidecar (ADR-0162).

Existing tests exercise the guard and the render pipeline in-process; these
tests drive the real ``ThreadingHTTPServer`` + ``RenderHandler`` over a TCP
socket, so the HTTP contract (status codes, content types, JSON access log)
is verified end-to-end exactly as a caller (and the platform readiness
probe) sees it.
"""

from __future__ import annotations

import http.client
import json
import sys
import threading
import time
from http.server import ThreadingHTTPServer
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import app  # noqa: E402  - the module under test lives one directory up

MAX_BODY_BYTES = 10 * 1024 * 1024


@pytest.fixture
def server():
    instance = ThreadingHTTPServer(("127.0.0.1", 0), app.RenderHandler)
    thread = threading.Thread(target=instance.serve_forever, daemon=True)
    thread.start()
    yield instance
    instance.shutdown()
    instance.server_close()


@pytest.fixture
def request_(server):
    def _request(method: str, path: str, body: bytes | None = None,
                 headers: dict | None = None) -> http.client.HTTPResponse:
        conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=15)
        try:
            conn.request(method, path, body=body, headers=headers or {})
            return conn.getresponse()
        finally:
            conn.close()

    return _request


def test_health_returns_ok_json(request_):
    response = request_("GET", "/health")
    assert response.status == 200
    assert response.getheader("Content-Type") == "application/json"
    assert json.loads(response.read()) == {"status": "ok"}


def test_unknown_get_path_returns_404(request_):
    response = request_("GET", "/nope")
    assert response.status == 404
    assert json.loads(response.read()) == {"error": "not found"}


def test_unknown_post_path_returns_404(request_):
    body = b"<html><body>x</body></html>"
    response = request_("POST", "/renderx", body=body,
                        headers={"Content-Length": str(len(body))})
    assert response.status == 404


def test_render_valid_html_returns_pdf(request_):
    body = b"<html><body><h1>Statement</h1></body></html>"
    response = request_("POST", "/render", body=body,
                        headers={"Content-Length": str(len(body))})
    assert response.status == 200
    assert response.getheader("Content-Type") == "application/pdf"
    assert response.read().startswith(b"%PDF-")


def test_render_without_content_length_returns_411(server):
    # http.client adds Content-Length automatically whenever a body is passed,
    # so write the request line and headers by hand to omit it entirely.
    conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=15)
    try:
        conn.putrequest("POST", "/render")
        conn.putheader("Content-Type", "text/html")
        conn.endheaders()
        response = conn.getresponse()
        assert response.status == 411
        assert json.loads(response.read()) == {"error": "Content-Length required"}
    finally:
        conn.close()


def test_render_non_integer_content_length_returns_400(request_):
    response = request_("POST", "/render", body=b"x",
                        headers={"Content-Length": "abc"})
    assert response.status == 400
    assert json.loads(response.read()) == {"error": "invalid Content-Length"}


def test_render_negative_content_length_returns_400(request_):
    response = request_("POST", "/render", body=b"x",
                        headers={"Content-Length": "-5"})
    assert response.status == 400


def test_render_non_utf8_body_returns_400(request_):
    body = b"\xff\xfe<html></html>"
    response = request_("POST", "/render", body=body,
                        headers={"Content-Length": str(len(body))})
    assert response.status == 400
    assert "UTF-8" in json.loads(response.read())["error"]


def test_render_oversized_body_returns_413_and_keeps_connection_reusable(request_, server):
    oversized = MAX_BODY_BYTES + 1
    conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=15)
    try:
        conn.putrequest("POST", "/render")
        conn.putheader("Content-Length", str(oversized))
        conn.endheaders()
        # Send exactly the declared body. A short write leaves the handler draining
        # subsequent bytes (including a follow-up request) as the oversized body.
        conn.send(b"x" * oversized)
        response = conn.getresponse()
        assert response.status == 413
        payload = json.loads(response.read())
        assert payload["max_bytes"] == MAX_BODY_BYTES
        # The handler drained the body, so the same connection accepts another
        # request without a reset.
        conn.request("GET", "/health")
        follow_up = conn.getresponse()
        assert follow_up.status == 200
        assert json.loads(follow_up.read()) == {"status": "ok"}
    finally:
        conn.close()


def _access_log_entries(capsys) -> list[dict]:
    return [
        json.loads(line)
        for line in capsys.readouterr().out.splitlines()
        if line.strip().startswith("{")
    ]


def test_access_log_lines_are_structured_json(request_, capsys):
    response = request_("GET", "/health")
    assert response.status == 200
    response.read()
    # The handler writes the log line on its own thread after the response is
    # sent, so poll briefly instead of asserting on a racy single read.
    deadline = time.monotonic() + 5
    entry = None
    while time.monotonic() < deadline:
        entry = next(
            (line for line in _access_log_entries(capsys) if line.get("path") == "/health"),
            None,
        )
        if entry is not None:
            break
        time.sleep(0.05)
    assert entry is not None, "no structured access log for /health"
    assert entry["method"] == "GET"
    assert entry["status"] == 200
    assert isinstance(entry["duration_ms"], (int, float))
