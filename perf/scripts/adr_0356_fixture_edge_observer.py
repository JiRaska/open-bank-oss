# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Local-only, read-only Customer Edge observer for a v1 fixture handoff.

This consumer validates the party/account sidecar against the run's immutable flat manifest,
then performs normal authenticated Edge GETs before exposing a verified pool. The caller must
provide the real customer-token issuer for the owned local test realm; this module has no
default identity, credentials, SQL access, write route, redirect handling, or non-loopback
target.
"""

from __future__ import annotations

import http.client
import json
import re
import threading
import time
from collections.abc import Callable, Mapping
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

from adr_0356_verified_fixture import (
    FixtureVerificationError,
    VerifiedFixtureBinding,
    _parse_groups,
    verify_owned_funded_binding,
)

MAX_BODY_BYTES = 16 * 1024
MAX_RESPONSE_BYTES = 64 * 1024
MAX_OBSERVATION_SECONDS = 60.0
TOKEN_PATTERN = re.compile(r"[A-Za-z0-9._~+/-]+=*")
LOOPBACK_ORIGIN = re.compile(r"http://127\.0\.0\.1:([1-9][0-9]{0,4})")
OWNER_PATH = "/v1/k6-fixture-owners"


class FixtureEdgeObserver:
    """Fetch account, owner-access, and balance evidence for the configured fixture Party IDs."""

    def __init__(
        self,
        edge_origin: str,
        token_for_party: Callable[[str], str | None],
        required_funding: Decimal | str,
    ) -> None:
        match = LOOPBACK_ORIGIN.fullmatch(edge_origin)
        if match is None or int(match[1]) > 65535:
            raise ValueError("Customer Edge observer must use an explicit HTTP 127.0.0.1 port")
        if not callable(token_for_party):
            raise ValueError("a local customer-token provider is required")
        self._port = int(match[1])
        self._token_for_party = token_for_party
        self._required_funding = Decimal(str(required_funding))
        if not self._required_funding.is_finite() or self._required_funding <= 0:
            raise ValueError("required funding must be a positive finite amount")

    def verify(self, binding: Any, assignments: Mapping[str, Any]) -> VerifiedFixtureBinding:
        independent = _parse_groups(assignments, "independent_groups", binding.independent_account_ids)
        contention = _parse_groups(assignments, "contention_groups", binding.contention_account_ids)
        expected_ids = tuple(binding.independent_account_ids) + tuple(binding.contention_account_ids)
        assigned_ids = tuple(account_id for group in independent + contention for account_id in group.account_ids)
        if len(set(assigned_ids)) != len(assigned_ids) or set(assigned_ids) != set(expected_ids):
            raise FixtureVerificationError("owner assignment IDs must be unique and match the manifest before reads")
        deadline = time.monotonic() + MAX_OBSERVATION_SECONDS
        observations: dict[str, dict[str, Any]] = {}
        party_tokens: dict[str, str] = {}
        for group in independent + contention:
            token = party_tokens.get(group.party_id)
            if token is None:
                try:
                    token = self._token_for_party(group.party_id)
                except Exception:
                    raise FixtureVerificationError("local customer token is unavailable") from None
                if not isinstance(token, str) or TOKEN_PATTERN.fullmatch(token) is None:
                    raise FixtureVerificationError("local customer token is unavailable")
                party_tokens[group.party_id] = token
            for account_id in group.account_ids:
                observations[account_id] = self._observe_account(account_id, token, deadline)
        return verify_owned_funded_binding(
            binding,
            owner_assignments=assignments,
            observations=observations,
            required_funding=self._required_funding,
        )

    def _observe_account(self, account_id: str, token: str, deadline: float) -> dict[str, Any]:
        headers = {"Authorization": f"Bearer {token}", "Accept": "application/json"}
        account_status, account = self._get(f"/customer/v1/accounts/{account_id}", headers, deadline)
        access_status, access = self._get(f"/customer/v1/accounts/{account_id}/access", headers, deadline)
        balance_status, balance = self._get(f"/customer/v1/balances/{account_id}", headers, deadline)
        return {
            "account_http_status": account_status,
            "account": account,
            "access_http_status": access_status,
            "access": access,
            "balance_http_status": balance_status,
            "balance": balance,
        }

    def _get(self, path: str, headers: Mapping[str, str], deadline: float) -> tuple[int, Any]:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise FixtureVerificationError("Customer Edge fixture observation exceeded its time bound")
        connection = http.client.HTTPConnection("127.0.0.1", self._port, timeout=min(5.0, remaining))
        try:
            connection.request("GET", path, headers=dict(headers))
            with connection.getresponse() as response:
                if response.status != 200:
                    raise FixtureVerificationError(f"Customer Edge returned HTTP {response.status} for a fixture read")
                if response.headers.get_content_type() != "application/json":
                    raise FixtureVerificationError("Customer Edge fixture read is not JSON")
                body = response.read(MAX_RESPONSE_BYTES + 1)
                if len(body) > MAX_RESPONSE_BYTES:
                    raise FixtureVerificationError("Customer Edge fixture read exceeds the response limit")
        except FixtureVerificationError:
            raise
        except (OSError, http.client.HTTPException):
            raise FixtureVerificationError("Customer Edge fixture read did not complete") from None
        finally:
            connection.close()
        try:
            return 200, json.loads(body, parse_float=Decimal)
        except (ValueError, RecursionError):
            raise FixtureVerificationError("Customer Edge fixture read returned invalid JSON") from None


class FixtureOwnershipServer(ThreadingHTTPServer):
    """Ephemeral loopback endpoint for k6's credential-free Party/account assignment sidecar."""

    daemon_threads = True

    def __init__(self, port: int, binding: Any, observer: FixtureEdgeObserver):
        super().__init__(("127.0.0.1", port), FixtureOwnershipRequestHandler)
        self.binding = binding
        self.observer = observer
        self.verified_binding: VerifiedFixtureBinding | None = None
        self._verify_lock = threading.Lock()

    def verify_once(self, assignments: Mapping[str, Any]) -> VerifiedFixtureBinding:
        with self._verify_lock:
            verified = self.observer.verify(self.binding, assignments)
            if self.verified_binding is not None and self.verified_binding != verified:
                raise FixtureVerificationError("run already has a different verified owner binding")
            self.verified_binding = verified
            return verified


class FixtureOwnershipRequestHandler(BaseHTTPRequestHandler):
    server: FixtureOwnershipServer

    def do_POST(self) -> None:
        if self.path != OWNER_PATH:
            self.send_error(404)
            return
        if self.headers.get("Transfer-Encoding"):
            self.send_error(400, "chunked requests are not accepted")
            return
        content_length = self.headers.get("Content-Length")
        if content_length is None or not content_length.isascii() or not content_length.isdigit():
            self.send_error(411)
            return
        size = int(content_length)
        if size > MAX_BODY_BYTES:
            self.send_error(413)
            return
        if self.headers.get_content_type() != "application/json":
            self.send_error(415)
            return
        raw = self.rfile.read(size)
        try:
            assignments = json.loads(raw)
            self.server.verify_once(assignments)
        except (UnicodeDecodeError, json.JSONDecodeError, FixtureVerificationError, TypeError, ValueError):
            self.send_error(422, "fixture ownership could not be verified")
            return
        self.send_response(204)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, _format: str, *_args: Any) -> None:
        # Do not log request bodies, account IDs, Party IDs, or authorization information.
        return
