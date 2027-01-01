# SPDX-License-Identifier: Apache-2.0
"""Create a new private lab package. No runtime, addresses, tokens or access rights are provisioned."""

import argparse
import json
import os
import sqlite3
from pathlib import Path
from tempfile import TemporaryDirectory

from pilot import build_lab, initialize, stage_company


def prepare(directory, approved_origins, *, device_only=False):
    if not directory.is_absolute() or directory.resolve() != directory:
        raise ValueError("absolute private installation path required")
    parent = directory.parent.stat()
    if parent.st_uid != os.getuid() or parent.st_mode & 0o077:
        raise ValueError("private owner directory required")
    realm, config = build_lab(*approved_origins, approved_origins)
    if type(device_only) is not bool:
        raise ValueError("invalid pilot mode")
    config["deviceOnly"] = device_only
    if device_only:
        # Keep bank challenge decisions unavailable even as an optional scope.
        (mobile,) = realm["clients"]
        mobile["optionalClientScopes"].remove("sca:decide")
        realm["clientScopes"] = [
            s for s in realm["clientScopes"] if s["name"] != "sca:decide"
        ]
    with TemporaryDirectory(dir=directory.parent) as scratch:
        root = Path(scratch)
        for file, value in [("realm.json", realm), ("client.blocked.json", config)]:
            path = root / file
            with path.open("x") as out:
                os.fchmod(out.fileno(), 0o600)
                json.dump(value, out, indent=2)
                out.write("\n")
        ledger = root / "enrollment.sqlite"
        ledger.touch(mode=0o600, exist_ok=False)
        db = sqlite3.connect(ledger)
        try:
            initialize(db, device_only=device_only)
            with db:
                db.execute("BEGIN IMMEDIATE")
                if not device_only:
                    stage_company(db)
            if (
                db.execute("PRAGMA integrity_check").fetchall() != [("ok",)]
                or db.execute("PRAGMA foreign_key_check").fetchall()
            ):
                raise RuntimeError("invalid lab storage")
        finally:
            db.close()
        # Exclusive destination prevents replacing an earlier tester's database even on a retry.
        directory.mkdir(mode=0o700)
        for path in root.iterdir():
            path.rename(directory / path.name)


if __name__ == "__main__":
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("directory", type=Path)
    args.add_argument(
        "installation", type=Path, help="reviewed origins, in order: IAM, mobile, edge"
    )
    args.add_argument(
        "--device-only", action="store_true", help="omit company and commercial paths"
    )
    options = args.parse_args()
    hosts = json.loads(options.installation.read_text())
    if not isinstance(hosts, list) or len(hosts) != 3:
        raise ValueError("expected three origins")
    prepare(options.directory, tuple(hosts), device_only=options.device_only)
    if options.device_only:
        print("BLOCKED: personal device only, no companies, invitations or grants.")
    else:
        print("BLOCKED: one local company pending KYB, no invitations or grants.")
