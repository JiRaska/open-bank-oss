"""Project the latest complete daily posture scan into the private admin console overview.

The daily scan measures a few checks; the reviewed overview (`overview.json`) covers many more.
This job never writes the reviewed document. It publishes `overview-daily.json` beside it:
measured checks come from the scan, everything else is carried over and marked as carried,
with the date of the review it comes from. It reads only the check counts in `summary.json`,
and logs neither resource identifiers nor report contents.
"""
import base64
import json
import os
import ssl
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

REVIEWED_KEY = "overview.json"
DAILY_KEY = "overview-daily.json"
MAX_BYTES = 175_000  # the console refuses more than 240 000 base64 characters
DAILY_ONLY = "daily."

# (provider, Prowler check): (finding id, severity, title). An id without the "daily." prefix is
# the reviewed finding that measures the same thing on the same target, so the scan may update or
# close it. A check with a narrower target than the reviewed one needs its own "daily." id: a pass
# in one namespace must not close a cluster-wide finding.
CHECKS = {
    ("aws", "eks_cluster_not_publicly_accessible"):
        ("aws.eks.public_ipv4", "high", "EKS public endpoint permits all IPv4"),
    ("aws", "eks_control_plane_logging_all_types_enabled"):
        ("aws.eks.logging", "medium", "EKS control-plane log coverage"),
    ("aws", "s3_bucket_level_public_access_block"):
        ("daily.aws.s3.backup_public_access_block", "high", "Backup bucket public access block"),
    ("aws", "s3_bucket_default_encryption"):
        ("daily.aws.s3.backup_default_encryption", "medium", "Backup bucket default encryption"),
    ("kubernetes", "core_minimize_privileged_containers"):
        ("daily.kubernetes.ledger_privileged_containers", "high", "Privileged containers in the ledger namespace"),
}


def measured(summary):
    """Return {(provider, check): (pass, fail)}, or None unless every expected check has a result."""
    result = {}
    try:
        for provider, check in CHECKS:
            if summary[provider]["complete"] is not True:
                return None
            counts = summary[provider]["checks"][check]
            passed, failed = counts["PASS"], counts["FAIL"]
            if type(passed) is not int or type(failed) is not int or min(passed, failed) < 0 or passed + failed == 0:
                return None
            result[provider, check] = passed, failed
    except (KeyError, TypeError):
        return None
    return result


def instant(document):
    value = datetime.fromisoformat(document["finished"].replace("Z", "+00:00"))
    if value.tzinfo is None:
        raise ValueError("finished has no time zone")
    return value


def by_id(document):
    findings = {item["id"]: item for item in document["activeFindings"]}
    if len(findings) != document["active"]:
        raise ValueError("active findings do not match their count")
    return findings


def project(results, finished, reviewed, previous=None):
    """Build the daily document. `previous` is the last daily document, if there is one."""
    baseline = by_id(reviewed)
    before = by_id(previous) if previous else {}
    if previous and previous["review"]["run"] == reviewed["run"]:
        prior = before
    else:  # first projection, or a newer review: it decides which of its own findings are open
        prior = baseline | {key: item for key, item in before.items() if key.startswith(DAILY_ONLY)}

    active, new = [], []
    for source, (passed, failed) in results.items():
        key, severity, title = CHECKS[source]
        if not failed:
            continue
        known = prior.get(key)
        item = {
            "id": key, "title": title, "severity": severity,
            "fact": f"Daily scan: {failed} of {passed + failed} measured targets failed.",
            # Triage belongs to one opening of one finding. A new or reopened one has none yet.
            "firstSeen": known.get("firstSeen") if known else finished.isoformat(),
            "triage": known.get("triage") if known else None,
            "triagedIn": known.get("triagedIn") if known else None,
        }
        active.append(item)
        if not known:
            new.append(item)
    remeasured = {key for key, _, _ in CHECKS.values()}
    carried = [{**item, "carried": True} for key, item in baseline.items() if key not in remeasured]
    active = sorted(active + carried, key=lambda item: (item["severity"] != "high", item["id"]))
    return {
        "run": finished.strftime("%Y%m%dT%H%M%SZ"), "finished": finished.isoformat(),
        "active": len(active), "findings": new, "activeFindings": active,
        # The scan cannot derive these. The console shows them with the date of the review.
        "unverified": reviewed["unverified"], "cis": reviewed["cis"], "fixes": reviewed["fixes"],
        "review": {"run": reviewed["run"], "finished": reviewed["finished"],
                   "carried": len(carried), "measuredChecks": len(results)},
    }


def latest_complete(s3, bucket, after):
    """Newest complete run that finished after `after`: (counts, finished), or None."""
    objects = []
    for page in s3.get_paginator("list_objects_v2").paginate(Bucket=bucket, Prefix="reports/"):
        objects += [item for item in page.get("Contents", []) if item["Key"].endswith("/summary.json")]
    # The scan writes summary.json last, so its timestamp is the end of the run.
    for item in sorted(objects, key=lambda entry: entry["LastModified"], reverse=True):
        finished = item["LastModified"].astimezone(timezone.utc)
        if finished <= after:
            return None
        try:
            results = measured(json.loads(s3.get_object(Bucket=bucket, Key=item["Key"])["Body"].read()))
        except ValueError:
            results = None
        if results is not None:
            return results, finished
        print("Skipped an incomplete scan")
    return None


def decode(data, key):
    return json.loads(base64.b64decode(data[key]))


def usable_previous(data):
    if DAILY_KEY not in data:
        return None
    try:
        previous = decode(data, DAILY_KEY)
        by_id(previous), instant(previous), previous["review"]["run"]
        return previous
    except (KeyError, TypeError, ValueError, AttributeError):
        print("Rebuilding an unreadable daily overview")
        return None


def refresh(s3, bucket, secret):
    """Return the merge patch for the overview Secret, or None when there is nothing newer."""
    data = secret["data"]
    reviewed = decode(data, REVIEWED_KEY)
    previous = usable_previous(data)
    after = max(instant(document) for document in (reviewed, previous) if document)
    latest = latest_complete(s3, bucket, after)
    if latest is None:
        return None
    body = json.dumps(project(*latest, reviewed, previous), ensure_ascii=False).encode()
    if len(body) > MAX_BYTES:
        raise ValueError("overview is too large")
    return {
        # Refuses the write when somebody published a review in the meantime.
        "metadata": {"resourceVersion": secret["metadata"]["resourceVersion"]},
        "data": {DAILY_KEY: base64.b64encode(body).decode()},
    }


def secret_api(method="GET", patch=None):
    account = Path("/var/run/secrets/kubernetes.io/serviceaccount")
    request = urllib.request.Request(
        "https://kubernetes.default.svc" + os.environ["OVERVIEW_PATH"], method=method,
        data=None if patch is None else json.dumps(patch).encode(),
        headers={"Authorization": "Bearer " + (account / "token").read_text().strip(),
                 "Content-Type": "application/merge-patch+json"},
    )
    context = ssl.create_default_context(cafile=str(account / "ca.crt"))
    with urllib.request.urlopen(request, context=context, timeout=15) as response:
        return json.load(response)


def main():
    try:
        import boto3
        patch = refresh(boto3.client("s3"), os.environ["REPORT_BUCKET"], secret_api())
        if patch is None:
            print("No newer complete scan; the overview is unchanged")
            return 0
        secret_api("PATCH", patch)
    except Exception as error:  # AWS and Kubernetes messages name accounts and resources
        print(f"Overview not updated: {type(error).__name__}")
        return 1
    print("Overview updated")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
