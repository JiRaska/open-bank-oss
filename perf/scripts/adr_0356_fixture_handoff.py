# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Loopback-only receiver for the v1 synthetic fixture manifest from the k6 setup."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import pathlib
import re
import stat
import tempfile
import threading
import uuid
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

MAX_BODY_BYTES = 16 * 1024
MAX_ACCOUNT_IDS = 23
FIXTURE_SOURCE = "open-bank-oss/perf/k6/money-path-write-benchmark"
MANIFEST_FILENAME = "fixture-manifest-v1.json"
MANIFEST_FIELDS = {
    "schema_version",
    "source",
    "currency",
    "funding_amount",
    "independent_account_ids",
    "contention_account_ids",
}


class InvalidFixtureManifest(ValueError):
    pass


class FixtureRunConflict(ValueError):
    pass


def canonical_run_id(value: str) -> str:
    try:
        canonical = str(uuid.UUID(value))
    except (ValueError, AttributeError) as exc:
        raise ValueError("run_id must be a canonical lowercase UUID") from exc
    if value != canonical:
        raise ValueError("run_id must be a canonical lowercase UUID")
    return canonical


def _require_private_directory(path: pathlib.Path) -> None:
    if path.is_symlink() or not path.is_dir() or stat.S_IMODE(path.stat().st_mode) & 0o077:
        raise OSError("fixture artifact directories must be real and private to the current user")


@dataclass(frozen=True)
class FixtureManifest:
    currency: str
    funding_amount: str
    independent_account_ids: tuple[str, ...]
    contention_account_ids: tuple[str, ...]

    @classmethod
    def parse(cls, raw: Any) -> FixtureManifest:
        if not isinstance(raw, dict) or set(raw) != MANIFEST_FIELDS:
            raise InvalidFixtureManifest("manifest fields do not match schema version 1")
        if raw["schema_version"] != 1 or isinstance(raw["schema_version"], bool):
            raise InvalidFixtureManifest("unsupported manifest schema_version")
        if raw["source"] != FIXTURE_SOURCE:
            raise InvalidFixtureManifest("unexpected fixture source")
        if raw["currency"] != "CZK" or raw["funding_amount"] != "1000000.00":
            raise InvalidFixtureManifest("funding metadata does not match the local k6 fixture contract")

        independent = raw["independent_account_ids"]
        contention = raw["contention_account_ids"]
        if not isinstance(independent, list) or not isinstance(contention, list):
            raise InvalidFixtureManifest("account ID pools must be arrays")
        if len(independent) < 2 or len(contention) < 2 or len(independent) + len(contention) > MAX_ACCOUNT_IDS:
            raise InvalidFixtureManifest("each account pool needs two IDs; at most 23 IDs are accepted")
        ids = independent + contention
        if any(not isinstance(value, str) or not value or len(value) > 128 for value in ids):
            raise InvalidFixtureManifest("account IDs must be non-empty strings of at most 128 characters")
        if len(set(ids)) != len(ids):
            raise InvalidFixtureManifest("account IDs must be unique across both pools")
        return cls(
            currency=raw["currency"],
            funding_amount=raw["funding_amount"],
            independent_account_ids=tuple(independent),
            contention_account_ids=tuple(contention),
        )

    def as_dict(self) -> dict[str, Any]:
        return {
            "schema_version": 1,
            "source": FIXTURE_SOURCE,
            "currency": self.currency,
            "funding_amount": self.funding_amount,
            "independent_account_ids": list(self.independent_account_ids),
            "contention_account_ids": list(self.contention_account_ids),
        }

    def canonical_bytes(self) -> bytes:
        return (json.dumps(self.as_dict(), sort_keys=True, separators=(",", ":")) + "\n").encode("utf-8")


@dataclass(frozen=True)
class FixtureBinding:
    run_id: str
    manifest_sha256: str
    currency: str
    funding_amount: str
    independent_account_ids: tuple[str, ...]
    contention_account_ids: tuple[str, ...]

    def __post_init__(self) -> None:
        canonical_run_id(self.run_id)
        if not re.fullmatch(r"[0-9a-f]{64}", self.manifest_sha256):
            raise ValueError("fixture binding needs a SHA-256 manifest digest")
        if not isinstance(self.independent_account_ids, tuple) or not isinstance(self.contention_account_ids, tuple):
            raise TypeError("fixture binding account pools must be immutable tuples")
        ids = self.independent_account_ids + self.contention_account_ids
        if len(self.independent_account_ids) < 2 or len(self.contention_account_ids) < 2 or len(ids) > MAX_ACCOUNT_IDS:
            raise ValueError("fixture binding account pools are outside the v1 bounds")
        if any(not isinstance(value, str) or not value or len(value) > 128 for value in ids):
            raise ValueError("fixture binding account IDs must be bounded non-empty strings")
        if len(set(ids)) != len(ids):
            raise ValueError("fixture binding account IDs must be unique")


def load_fixture_binding(artifact_root: pathlib.Path, run_id: str) -> FixtureBinding:
    """Load the immutable fixture artifact for exactly one canonical run ID."""
    canonical = canonical_run_id(run_id)
    path = artifact_root / canonical / MANIFEST_FILENAME
    try:
        _require_private_directory(artifact_root)
        _require_private_directory(path.parent)
        info = path.stat(follow_symlinks=False)
        if path.is_symlink() or not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o400 or info.st_size > MAX_BODY_BYTES:
            raise OSError("fixture artifact must be a bounded, read-only regular file")
        raw = json.loads(path.read_text(encoding="utf-8"))
        manifest = FixtureManifest.parse(raw)
    except (OSError, json.JSONDecodeError, InvalidFixtureManifest) as exc:
        raise ValueError(f"no valid fixture manifest is bound to run {canonical}") from exc
    payload = manifest.canonical_bytes()
    return FixtureBinding(
        run_id=canonical,
        manifest_sha256=hashlib.sha256(payload).hexdigest(),
        currency=manifest.currency,
        funding_amount=manifest.funding_amount,
        independent_account_ids=manifest.independent_account_ids,
        contention_account_ids=manifest.contention_account_ids,
    )


class RunFixtureStore:
    """Binds one exact manifest to one immutable run ID using atomic no-replace publication."""

    def __init__(self, artifact_root: pathlib.Path, run_id: str):
        self.run_id = canonical_run_id(run_id)
        self.artifact_root = artifact_root
        self.run_dir = artifact_root / self.run_id
        self.manifest_path = self.run_dir / MANIFEST_FILENAME
        self._lock = threading.Lock()
        self._bound: FixtureBinding | None = None

    def bind(self, manifest: FixtureManifest) -> tuple[FixtureBinding, bool]:
        payload = manifest.canonical_bytes()
        digest = hashlib.sha256(payload).hexdigest()
        binding = FixtureBinding(
            run_id=self.run_id,
            manifest_sha256=digest,
            currency=manifest.currency,
            funding_amount=manifest.funding_amount,
            independent_account_ids=manifest.independent_account_ids,
            contention_account_ids=manifest.contention_account_ids,
        )
        with self._lock:
            if self._bound is not None:
                if self._bound.manifest_sha256 != digest:
                    raise FixtureRunConflict("run_id is already bound to another fixture manifest")
                return self._bound, False

            self.artifact_root.mkdir(parents=True, mode=0o700, exist_ok=True)
            self.run_dir.mkdir(mode=0o700, exist_ok=True)
            _require_private_directory(self.artifact_root)
            _require_private_directory(self.run_dir)
            descriptor, temp_name = tempfile.mkstemp(prefix=".fixture-manifest-", dir=self.run_dir)
            try:
                with os.fdopen(descriptor, "wb") as target:
                    target.write(payload)
                    target.flush()
                    os.fsync(target.fileno())
                    os.fchmod(target.fileno(), 0o400)
                try:
                    # The complete private temp file becomes visible atomically; link() never
                    # replaces an existing run binding, including one created by another process.
                    os.link(temp_name, self.manifest_path, follow_symlinks=False)
                except FileExistsError:
                    try:
                        info = self.manifest_path.stat(follow_symlinks=False)
                        if self.manifest_path.is_symlink() or not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o400 or info.st_size > MAX_BODY_BYTES:
                            raise OSError("existing fixture artifact is not a bounded, read-only regular file")
                        existing = FixtureManifest.parse(json.loads(self.manifest_path.read_text(encoding="utf-8")))
                    except (OSError, json.JSONDecodeError, InvalidFixtureManifest) as exc:
                        raise FixtureRunConflict("existing run fixture artifact is not a valid immutable v1 binding") from exc
                    if existing.canonical_bytes() != payload:
                        raise FixtureRunConflict("run_id is already bound to another fixture manifest") from None
                    self._bound = binding
                    return binding, False

                dir_descriptor = os.open(self.run_dir, os.O_RDONLY)
                try:
                    os.fsync(dir_descriptor)
                finally:
                    os.close(dir_descriptor)
                self._bound = binding
                return binding, True
            finally:
                pathlib.Path(temp_name).unlink(missing_ok=True)


class FixtureServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, port: int, store: RunFixtureStore):
        # Deliberately fixed to IPv4 loopback; there is no bind-host option.
        super().__init__(("127.0.0.1", port), FixtureRequestHandler)
        self.store = store


class FixtureRequestHandler(BaseHTTPRequestHandler):
    server: FixtureServer

    def do_POST(self) -> None:
        if self.path != "/v1/k6-fixtures":
            self.send_error(404)
            return
        if self.headers.get("Transfer-Encoding"):
            self.send_error(400, "transfer encoding is not accepted")
            return
        if self.headers.get_content_type() != "application/json":
            self.send_error(415, "application/json is required")
            return
        raw_length = self.headers.get("Content-Length", "")
        if not re.fullmatch(r"[1-9][0-9]{0,4}", raw_length):
            self.send_error(400, "a bounded Content-Length is required")
            return
        length = int(raw_length)
        if length > MAX_BODY_BYTES:
            self.send_error(413, "fixture manifest is too large")
            return
        try:
            raw = json.loads(self.rfile.read(length))
            manifest = FixtureManifest.parse(raw)
            binding, created = self.server.store.bind(manifest)
        except (json.JSONDecodeError, UnicodeDecodeError, InvalidFixtureManifest) as exc:
            self.send_error(400, str(exc))
            return
        except FixtureRunConflict as exc:
            self.send_error(409, str(exc))
            return
        except OSError:
            self.send_error(500, "could not persist fixture binding")
            return

        self.send_response(201 if created else 204)
        self.send_header("X-Run-ID", binding.run_id)
        self.send_header("X-Fixture-Manifest-SHA256", binding.manifest_sha256)
        self.end_headers()

    def log_message(self, _format: str, *_args: Any) -> None:
        # Never log request bodies, account IDs, or credentials.
        return


def serve(run_id: str, artifact_root: pathlib.Path, port: int) -> None:
    server = FixtureServer(port, RunFixtureStore(artifact_root, run_id))
    print(f"fixture consumer bound to 127.0.0.1:{server.server_port} for run {server.store.run_id}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-id", required=True, help="canonical UUID that immutably names this local run")
    parser.add_argument("--artifact-root", required=True, type=pathlib.Path, help="local directory for private run artifacts")
    parser.add_argument("--port", required=True, type=int, help="loopback listener port (1-65535)")
    args = parser.parse_args(argv)
    try:
        canonical_run_id(args.run_id)
    except ValueError as exc:
        parser.error(str(exc))
    if args.port < 1 or args.port > 65535:
        parser.error("--port must be 1-65535")
    serve(args.run_id, args.artifact_root, args.port)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
