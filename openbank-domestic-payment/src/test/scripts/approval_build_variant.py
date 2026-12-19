"""Check the Domestic approval Arc registration produced by Quarkus augmentation."""
import argparse
import hashlib
import json
import re
import subprocess
import sys
import zipfile
from pathlib import Path

PG_STORE = "com/openbank/domestic/infrastructure/approval/PostgresApprovalStore_Bean.class"
PG_RETENTION = "com/openbank/domestic/infrastructure/approval/ApprovalRetention_Bean.class"
REDIS_STORE = re.compile(
    r"com/openbank/libs/approval/impl/RedisApprovalStoreProducer_ProducerMethod_approvalStore_[-_0-9a-zA-Z]+_Bean\.class"
)
SERVICE = "openbank-domestic-payment"


def approval_variant(package):
    generated = package / "quarkus/generated-bytecode.jar"
    if generated.is_symlink() or not generated.is_file():
        raise ValueError("missing-generated-bytecode")
    with zipfile.ZipFile(generated) as archive:
        members = archive.namelist()
    postgres = members.count(PG_STORE)
    retention = members.count(PG_RETENTION)
    redis = sum(bool(REDIS_STORE.fullmatch(member)) for member in members)
    if (postgres, retention, redis) == (1, 1, 0):
        return "postgres"
    if (postgres, retention, redis) == (0, 0, 1):
        return "redis"
    raise ValueError("missing-or-ambiguous-approval-binding")


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def inspect(root, expected):
    base = root / SERVICE / "build"
    package = base / "quarkus-app"
    actual = approval_variant(package)
    if actual != expected:
        raise ValueError("wrong-approval-binding")
    sbom = base / "reports/bom.json"
    sbom_receipt = base / "reports/library-artifacts/verification.json"
    verification = subprocess.run(
        [sys.executable, str(root / ".github/scripts/verify-packaged-library-sbom.py"),
         "--sbom", str(sbom), "--receipt", str(sbom_receipt), "--quarkus-app", str(package),
         "--redact-failure"], capture_output=True, check=False,
    )
    if verification.returncode != 0:
        raise ValueError("canonical-packaged-sbom-check-failed")
    paths = sorted(package.rglob("*")) + [sbom, sbom_receipt]
    files = {}
    for member in paths:
        if member.is_symlink():
            raise ValueError("symlink-package-member")
        if member.is_dir():
            continue
        if not member.is_file():
            raise ValueError("invalid-package-member")
        files[member.relative_to(base).as_posix()] = sha256(member)
    if "quarkus-app/quarkus-run.jar" not in files:
        raise ValueError("missing-fast-jar-launcher")
    return {"schemaVersion": 1, "service": SERVICE, "approvalStore": actual, "files": files}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path("."))
    parser.add_argument("--expected", required=True, choices=["postgres", "redis"])
    args = parser.parse_args()
    try:
        observation = inspect(args.root.resolve(), args.expected)
    except (OSError, ValueError, zipfile.BadZipFile) as exc:
        print(f"NO_GO {exc if isinstance(exc, ValueError) else 'invalid-package'}", file=sys.stderr)
        return 1
    print(json.dumps(observation, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
