"""Run the sandbox posture checks and publish private, bounded OCSF evidence."""
import collections
import json
import os
import subprocess
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from uuid import uuid4

import boto3


AWS_CHECKS = (
    "s3_bucket_level_public_access_block",
    "s3_bucket_default_encryption",
    "eks_cluster_not_publicly_accessible",
    "eks_control_plane_logging_all_types_enabled",
)
KUBERNETES_CHECKS = ("core_minimize_privileged_containers",)


def scan(provider, checks, directory, options):
    directory.mkdir()
    with (directory / "scanner.log").open("w") as log:
        process = subprocess.run(
            ["/home/prowler/.venv/bin/prowler", provider, *options,
             "--checks", *checks, "--output-modes", "json-ocsf", "--output-directory", str(directory)],
            stdout=log, stderr=subprocess.STDOUT, check=False,
        )
    reports = list(directory.glob("*.ocsf.json"))
    if process.returncode not in (0, 3) or len(reports) != 1:
        return None, {}
    findings = json.loads(reports[0].read_text())
    counts = collections.Counter(
        (finding["metadata"]["event_code"], finding["status_code"])
        for finding in findings
    )
    summary = {
        check: {status: counts[check, status] for status in ("PASS", "FAIL")}
        for check in checks
    }
    complete = all(sum(result.values()) for result in summary.values())
    return reports[0] if complete else None, summary


def main():
    s3 = boto3.client("s3")
    bucket = os.environ["REPORT_BUCKET"]
    region = os.environ["AWS_REGION"]
    cluster = os.environ["CLUSTER_ARN"]
    backup_bucket = os.environ["BACKUP_BUCKET_ARN"]
    prefix = f"reports/{datetime.now(timezone.utc):%Y/%m/%d}/{uuid4()}"
    outcomes = {}
    with tempfile.TemporaryDirectory() as work:
        for provider, checks, options in (
            ("aws", AWS_CHECKS, ["--filter-region", region, "--resource-arn", backup_bucket, cluster]),
            ("kubernetes", KUBERNETES_CHECKS, ["--namespace", "ledger"]),
        ):
            directory = Path(work) / provider
            try:
                report, summary = scan(provider, checks, directory, options)
                outcomes[provider] = {"complete": report is not None, "checks": summary}
                if report is not None:
                    s3.put_object(
                        Bucket=bucket, Key=f"{prefix}/{provider}.ocsf.json",
                        Body=report.read_bytes(), ContentType="application/json",
                    )
                else:
                    s3.put_object(
                        Bucket=bucket, Key=f"{prefix}/{provider}.log",
                        Body=(directory / "scanner.log").read_bytes(), ContentType="text/plain",
                    )
            except (OSError, ValueError, KeyError, TypeError):
                outcomes[provider] = {"complete": False, "checks": {}}
        s3.put_object(
            Bucket=bucket, Key=f"{prefix}/summary.json",
            Body=json.dumps(outcomes), ContentType="application/json",
        )
    complete = all(result["complete"] for result in outcomes.values())
    print("Sandbox posture scan complete" if complete else "Sandbox posture scan incomplete")
    return 0 if complete else 1


if __name__ == "__main__":
    raise SystemExit(main())
