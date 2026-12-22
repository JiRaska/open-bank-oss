# SPDX-License-Identifier: Apache-2.0
"""Local-only tests for the exact k6 v1 synthetic fixture handoff."""

from __future__ import annotations

import http.client
import json
import pathlib
import sys
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "perf/scripts"))

from adr_0356_fixture_handoff import (
    FixtureManifest,
    FixtureRunConflict,
    FixtureServer,
    RunFixtureStore,
    load_fixture_binding,
)

RUN_ID = "7a2fd5e1-4ad4-5e29-95c8-81d1f6b7939a"


def manifest(independent: list[str] | None = None) -> dict[str, object]:
    return {
        "schema_version": 1,
        "source": "open-bank-oss/perf/k6/money-path-write-benchmark",
        "currency": "CZK",
        "funding_amount": "1000000.00",
        "independent_account_ids": independent or ["synthetic-independent-1", "synthetic-independent-2"],
        "contention_account_ids": ["synthetic-contention-1", "synthetic-contention-2"],
    }


class FixtureManifestValidationTest(unittest.TestCase):
    def test_exact_v1_shape_is_parsed_to_immutable_pools(self) -> None:
        parsed = FixtureManifest.parse(manifest())
        self.assertEqual(parsed.independent_account_ids, ("synthetic-independent-1", "synthetic-independent-2"))
        self.assertEqual(parsed.as_dict(), manifest())

    def test_rejects_extra_secret_fields_and_invalid_pools(self) -> None:
        with self.assertRaisesRegex(ValueError, "schema version 1"):
            FixtureManifest.parse({**manifest(), "access_token": "never-accepted"})
        with self.assertRaisesRegex(ValueError, "schema_version"):
            FixtureManifest.parse({**manifest(), "schema_version": True})
        with self.assertRaisesRegex(ValueError, "unique"):
            FixtureManifest.parse(manifest(["duplicate", "duplicate"]))
        with self.assertRaisesRegex(ValueError, "two IDs"):
            FixtureManifest.parse({**manifest(), "contention_account_ids": ["only-one"]})

    def test_run_id_must_be_canonical_uuid(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir, self.assertRaisesRegex(ValueError, "canonical lowercase UUID"):
            RunFixtureStore(pathlib.Path(temp_dir), "../unsafe")


class FixtureRunBindingTest(unittest.TestCase):
    def test_loopback_receiver_binds_exact_manifest_once_to_run_id(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = RunFixtureStore(pathlib.Path(temp_dir), RUN_ID)
            server = FixtureServer(0, store)
            self.assertEqual(server.server_address[0], "127.0.0.1")
            server_thread = threading.Thread(target=server.serve_forever, daemon=True)
            server_thread.start()
            try:
                body = json.dumps(manifest(), separators=(",", ":")).encode()
                conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=2)
                conn.request("POST", "/v1/k6-fixtures", body=body, headers={"Content-Type": "application/json"})
                first = conn.getresponse()
                self.assertEqual(first.status, 201)
                self.assertEqual(first.getheader("X-Run-ID"), RUN_ID)
                first_digest = first.getheader("X-Fixture-Manifest-SHA256")
                first.read()

                conn.request("POST", "/v1/k6-fixtures", body=body, headers={"Content-Type": "application/json"})
                duplicate = conn.getresponse()
                self.assertEqual(duplicate.status, 204)
                self.assertEqual(duplicate.getheader("X-Run-ID"), RUN_ID)
                self.assertEqual(duplicate.getheader("X-Fixture-Manifest-SHA256"), first_digest)
                duplicate.read()

                conn.request("POST", "/v1/k6-fixtures", body=json.dumps(manifest(["different-1", "different-2"])).encode(), headers={"Content-Type": "application/json"})
                conflict = conn.getresponse()
                self.assertEqual(conflict.status, 409)
                conflict.read()
                conn.close()

                saved = pathlib.Path(temp_dir) / RUN_ID / "fixture-manifest-v1.json"
                self.assertEqual(json.loads(saved.read_text()), manifest())
                self.assertEqual(saved.parent.stat().st_mode & 0o777, 0o700)
                self.assertEqual(saved.stat().st_mode & 0o777, 0o400)
                self.assertNotIn("token", saved.read_text())
                self.assertNotIn("secret", saved.read_text())
                self.assertEqual(load_fixture_binding(pathlib.Path(temp_dir), RUN_ID).run_id, RUN_ID)
            finally:
                server.shutdown()
                server.server_close()
                server_thread.join(timeout=2)

    def test_conflicting_manifest_after_restart_cannot_rebind_run(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            store = RunFixtureStore(pathlib.Path(temp_dir), RUN_ID)
            first, created = store.bind(FixtureManifest.parse(manifest()))
            self.assertTrue(created)
            repeated, created = RunFixtureStore(pathlib.Path(temp_dir), RUN_ID).bind(FixtureManifest.parse(manifest()))
            self.assertFalse(created)
            self.assertEqual(repeated, first)
            with self.assertRaises(FixtureRunConflict):
                RunFixtureStore(pathlib.Path(temp_dir), RUN_ID).bind(FixtureManifest.parse(manifest(["new-1", "new-2"])))

    def test_concurrent_store_instances_atomically_accept_one_manifest_and_reject_conflict(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            artifact_root = pathlib.Path(temp_dir)
            candidates = [manifest(), manifest(["other-1", "other-2"])]
            gate = threading.Barrier(2)

            def bind(candidate: dict[str, object]) -> str:
                store = RunFixtureStore(artifact_root, RUN_ID)
                parsed = FixtureManifest.parse(candidate)
                gate.wait(timeout=2)
                try:
                    _binding, created = store.bind(parsed)
                    return "created" if created else "identical"
                except FixtureRunConflict:
                    return "conflict"

            with ThreadPoolExecutor(max_workers=2) as pool:
                results = list(pool.map(bind, candidates))
            self.assertCountEqual(results, ["created", "conflict"])
            saved = json.loads((artifact_root / RUN_ID / "fixture-manifest-v1.json").read_text())
            self.assertIn(saved, candidates)
            self.assertEqual((artifact_root / RUN_ID / "fixture-manifest-v1.json").stat().st_mode & 0o777, 0o400)

    def test_concurrent_identical_store_instances_create_one_immutable_binding(self) -> None:
        with tempfile.TemporaryDirectory() as temp_dir:
            artifact_root = pathlib.Path(temp_dir)
            candidate = manifest()
            gate = threading.Barrier(2)

            def bind() -> tuple[str, str]:
                store = RunFixtureStore(artifact_root, RUN_ID)
                parsed = FixtureManifest.parse(candidate)
                gate.wait(timeout=2)
                _binding, created = store.bind(parsed)
                return ("created" if created else "identical", _binding.manifest_sha256)

            with ThreadPoolExecutor(max_workers=2) as pool:
                results = list(pool.map(lambda _index: bind(), range(2)))
            self.assertCountEqual([status for status, _digest in results], ["created", "identical"])
            self.assertEqual(len({digest for _status, digest in results}), 1)


if __name__ == "__main__":
    unittest.main()
