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


S3_CHECKS = ("s3_bucket_level_public_access_block", "s3_bucket_default_encryption")
EKS_CHECKS = ("eks_cluster_not_publicly_accessible", "eks_control_plane_logging_all_types_enabled")
NAMESPACES = json.loads(Path(__file__).with_name("posture-namespaces.json").read_text())
KUBERNETES_CHECKS = ("core_minimize_privileged_containers",)


def scan_targets(region, backup_bucket, evidence_bucket, cluster):
    aws_scope = ["--filter-region", region, "--resource-arn"]
    yield "aws-backup-bucket", "aws", S3_CHECKS, [*aws_scope, backup_bucket]
    yield "aws-evidence-bucket", "aws", S3_CHECKS, [*aws_scope, evidence_bucket]
    yield "aws-eks-cluster", "aws", EKS_CHECKS, [*aws_scope, cluster]
    for namespace in NAMESPACES:
        # Keep the original ledger key so its existing finding history can carry forward.
        key = "kubernetes" if namespace == "ledger" else f"kubernetes-{namespace}"
        yield key, "kubernetes", KUBERNETES_CHECKS, ["--namespace", namespace]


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
    evidence_bucket = os.environ["REPORT_BUCKET_ARN"]
    prefix = f"reports/{datetime.now(timezone.utc):%Y/%m/%d}/{uuid4()}"
    outcomes = {}
    with tempfile.TemporaryDirectory() as work:
        for target, provider, checks, options in scan_targets(region, backup_bucket, evidence_bucket, cluster):
            directory = Path(work) / target
            try:
                report, summary = scan(provider, checks, directory, options)
                outcomes[target] = {"complete": report is not None, "checks": summary}
                if report is not None:
                    s3.put_object(
                        Bucket=bucket, Key=f"{prefix}/{target}.ocsf.json",
                        Body=report.read_bytes(), ContentType="application/json",
                    )
                else:
                    s3.put_object(
                        Bucket=bucket, Key=f"{prefix}/{target}.log",
                        Body=(directory / "scanner.log").read_bytes(), ContentType="text/plain",
                    )
            except (OSError, ValueError, KeyError, TypeError):
                outcomes[target] = {"complete": False, "checks": {}}
        s3.put_object(
            Bucket=bucket, Key=f"{prefix}/summary.json",
            Body=json.dumps(outcomes), ContentType="application/json",
        )
    complete = all(result["complete"] for result in outcomes.values())
    print("Sandbox posture scan complete" if complete else "Sandbox posture scan incomplete")
    return 0 if complete else 1


if __name__ == "__main__":
    raise SystemExit(main())
