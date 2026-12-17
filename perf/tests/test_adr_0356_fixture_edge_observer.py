# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

from __future__ import annotations

import http.client
import json
import pathlib
import sys
import tempfile
import threading
import unittest
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from types import SimpleNamespace

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "perf/scripts"))

from adr_0356_fixture_edge_observer import FixtureEdgeObserver, FixtureOwnershipServer, load_local_party_tokens
from adr_0356_fixture_handoff import FixtureManifest, RunFixtureStore, load_fixture_binding

PARTY_A = "11111111-1111-4111-8111-111111111111"
PARTY_B = "11111111-1111-4111-8111-111111111112"
IDS = (
    "22222222-2222-4222-8222-222222222221",
    "22222222-2222-4222-8222-222222222222",
    "22222222-2222-4222-8222-222222222223",
    "22222222-2222-4222-8222-222222222224",
    "22222222-2222-4222-8222-222222222225",
    "22222222-2222-4222-8222-222222222226",
)
PARTY_BY_ID = {**{account_id: PARTY_A for account_id in IDS[:2]}, **{account_id: PARTY_B for account_id in IDS[2:]}}


def binding():
    return SimpleNamespace(
        run_id="33333333-3333-4333-8333-333333333333",
        manifest_sha256="a" * 64,
        currency="CZK",
        funding_amount="1000000.00",
        independent_account_ids=IDS[:4],
        contention_account_ids=IDS[4:],
    )


def assignments():
    return {
        "schema_version": 1,
        "source": "open-bank-oss/perf/k6/money-path-write-benchmark",
        "independent_groups": [
            {"party_id": PARTY_A, "account_ids": list(IDS[:2])},
            {"party_id": PARTY_B, "account_ids": list(IDS[2:4])},
        ],
        "contention_groups": [{"party_id": PARTY_B, "account_ids": list(IDS[4:])}],
    }


class EdgeStubHandler(BaseHTTPRequestHandler):
    wrong_owner_id: str | None = None
    underfunded_id: str | None = None
    seen: list[tuple[str, str, str | None]] = []

    def do_GET(self):
        self.__class__.seen.append((self.command, self.path, self.headers.get("Authorization")))
        parts = self.path.split("/")
        account_id = parts[-2] if parts[-1] == "access" else parts[-1]
        party_id = PARTY_BY_ID[account_id]
        if self.path.endswith("/access"):
            owner = PARTY_A if account_id == self.wrong_owner_id else party_id
            data = [{"source": "OWNER", "partyId": owner}]
        elif self.path.startswith("/customer/v1/accounts/"):
            data = {"id": account_id, "partyId": party_id, "currencyCode": "CZK", "status": "ACTIVE"}
        elif self.path.startswith("/customer/v1/balances/"):
            booked = "999999.99" if account_id == self.underfunded_id else "1000000.00"
            data = {"balances": [{
                "accountId": account_id,
                "currency": "CZK",
                "bookedAmount": booked,
                "availableAmount": "1000000.00",
                "reservedAmount": "0.00",
                "pendingAmount": "0.00",
            }]}
        else:
            self.send_error(404)
            return
        body = json.dumps(data).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, _format, *_args):
        return


class FixtureEdgeObserverTest(unittest.TestCase):
    def setUp(self):
        EdgeStubHandler.seen = []
        EdgeStubHandler.wrong_owner_id = None
        EdgeStubHandler.underfunded_id = None
        self.edge = ThreadingHTTPServer(("127.0.0.1", 0), EdgeStubHandler)
        self.edge_thread = threading.Thread(target=self.edge.serve_forever, daemon=True)
        self.edge_thread.start()
        self.edge_origin = f"http://127.0.0.1:{self.edge.server_port}"

    def tearDown(self):
        self.edge.shutdown()
        self.edge.server_close()
        self.edge_thread.join(timeout=2)

    def _post_sidecar(self, edge_observer):
        server = FixtureOwnershipServer(0, binding(), edge_observer)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=3)
            body = json.dumps(assignments()).encode()
            conn.request("POST", "/v1/k6-fixture-owners", body=body, headers={"Content-Type": "application/json"})
            response = conn.getresponse()
            status = response.status
            response.read()
            conn.close()
            return server, thread, status
        except Exception:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
            raise

    def test_reads_real_edge_shaped_owner_and_balance_routes_before_accepting_sidecar(self):
        issued_for = []

        def token_for_party(party_id):
            issued_for.append(party_id)
            return f"fixture-token-{party_id[-1]}"

        observer = FixtureEdgeObserver(self.edge_origin, token_for_party, Decimal("1000000.00"))
        server, thread, status = self._post_sidecar(observer)
        try:
            self.assertEqual(status, 204)
            self.assertIsNotNone(server.verified_binding)
            self.assertCountEqual(issued_for, [PARTY_A, PARTY_B])
            self.assertEqual(len(EdgeStubHandler.seen), len(IDS) * 3)
            self.assertTrue(all(method == "GET" for method, _path, _authorization in EdgeStubHandler.seen))
            self.assertTrue(all(auth and auth.startswith("Bearer fixture-token-") for _method, _path, auth in EdgeStubHandler.seen))
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_refuses_foreign_owner_or_incomplete_booked_funding(self):
        EdgeStubHandler.wrong_owner_id = IDS[2]
        observer = FixtureEdgeObserver(self.edge_origin, lambda party_id: "local-token", "1000000.00")
        server, thread, status = self._post_sidecar(observer)
        try:
            self.assertEqual(status, 422)
            self.assertIsNone(server.verified_binding)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

        EdgeStubHandler.wrong_owner_id = None
        EdgeStubHandler.underfunded_id = IDS[0]
        observer = FixtureEdgeObserver(self.edge_origin, lambda party_id: "local-token", "1000000.00")
        server, thread, status = self._post_sidecar(observer)
        try:
            self.assertEqual(status, 422)
            self.assertIsNone(server.verified_binding)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_refuses_party_group_without_its_own_customer_token(self):
        issued_for = []

        def token_for_party(party_id):
            issued_for.append(party_id)
            return "local-token" if party_id == PARTY_A else None

        observer = FixtureEdgeObserver(self.edge_origin, token_for_party, "1000000.00")
        server, thread, status = self._post_sidecar(observer)
        try:
            self.assertEqual(status, 422)
            self.assertIsNone(server.verified_binding)
            self.assertIn(PARTY_B, issued_for)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_owner_token_map_requires_private_file_and_canonical_party_bindings(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = pathlib.Path(temporary) / "party-tokens.json"
            path.write_text(json.dumps({"schema_version": 1, "party_tokens": {PARTY_A: "fixture-token-a"}}))
            path.chmod(0o600)
            self.assertEqual(load_local_party_tokens(path), {PARTY_A: "fixture-token-a"})

            path.chmod(0o644)
            with self.assertRaisesRegex(ValueError, "private regular file"):
                load_local_party_tokens(path)

            path.chmod(0o600)
            path.write_text(json.dumps({"schema_version": 1, "party_tokens": {"not-a-party": "fixture-token-a"}}))
            with self.assertRaisesRegex(ValueError, "invalid Party ID"):
                load_local_party_tokens(path)

    def test_k6_owner_sidecar_binds_to_the_immutable_manifest_before_edge_reads(self):
        with tempfile.TemporaryDirectory() as temporary:
            artifact_root = pathlib.Path(temporary)
            artifact_root.chmod(0o700)
            run_id = binding().run_id
            manifest = FixtureManifest("CZK", "1000000.00", IDS[:4], IDS[4:])
            RunFixtureStore(artifact_root, run_id).bind(manifest)
            observer = FixtureEdgeObserver(
                self.edge_origin,
                lambda party_id: f"fixture-token-{party_id[-1]}",
                "1000000.00",
            )
            server = FixtureOwnershipServer(
                0,
                lambda: load_fixture_binding(artifact_root, run_id),
                observer,
            )
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=3)
                body = json.dumps(assignments()).encode()
                conn.request("POST", "/v1/k6-fixture-owners", body=body,
                             headers={"Content-Type": "application/json"})
                response = conn.getresponse()
                status = response.status
                response.read()
                conn.close()
                self.assertEqual(status, 204)
                self.assertEqual(server.verified_binding.run_id, run_id)
                self.assertEqual(server.verified_binding.manifest_sha256, load_fixture_binding(artifact_root, run_id).manifest_sha256)
                self.assertEqual(len(EdgeStubHandler.seen), len(IDS) * 3)
                self.assertTrue(all(method == "GET" for method, _path, _authorization in EdgeStubHandler.seen))
            finally:
                server.shutdown()
                server.server_close()
                thread.join(timeout=2)


if __name__ == "__main__":
    unittest.main()
