"""Project the latest complete daily posture scan into the private admin console overview.

The daily scan measures a few checks; the reviewed overview (`overview.json`) covers many more.
This job never writes the reviewed document. It publishes `overview-daily.json` beside it:
measured checks come from the scan, everything else is carried over and marked as carried,
with the date of the review it comes from. It reads only the check counts in `summary.json`,
and logs neither resource identifiers nor report contents.
"""
import base64
import hashlib
import json
import os
import ssl
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

REVIEWED_KEY = "overview.json"
DAILY_KEY = "overview-daily.json"
MAX_BYTES = 175_000  # the console refuses more than 240 000 base64 characters
DAILY_ONLY = "daily."
MAX_SCAN_AGE = timedelta(hours=48)  # the console calls the overview out of date after the same time
CIS_MAPPINGS = json.loads(Path(__file__).with_name("posture-cis-mappings.json").read_text())
SEVERITY_ORDER = {"critical": 0, "high": 1}

# (provider, Prowler check): (finding id, severity, title). An id without the "daily." prefix is
# the reviewed finding that measures the same thing on the same target, so the scan may update or
# close it. A check with a narrower target than the reviewed one needs its own "daily." id: a pass
# in one namespace must not close a cluster-wide finding.
CHECKS = {
    ("aws-eks-cluster", "eks_cluster_not_publicly_accessible"):
        ("daily.aws.eks.public_endpoint", "high", "EKS public endpoint enabled"),
    ("aws-eks-cluster", "eks_control_plane_logging_all_types_enabled"):
        ("aws.eks.logging", "medium", "EKS control-plane log coverage"),
    ("aws-backup-bucket", "s3_bucket_level_public_access_block"):
        ("daily.aws.s3.backup_public_access_block", "high", "Backup bucket public access block"),
    ("aws-backup-bucket", "s3_bucket_default_encryption"):
        ("daily.aws.s3.backup_default_encryption", "medium", "Backup bucket default encryption"),
    ("aws-evidence-bucket", "s3_bucket_level_public_access_block"):
        ("daily.aws.s3.evidence_public_access_block", "high", "Evidence bucket public access block"),
    ("aws-evidence-bucket", "s3_bucket_default_encryption"):
        ("daily.aws.s3.evidence_default_encryption", "medium", "Evidence bucket default encryption"),
    ("kubernetes", "core_minimize_privileged_containers"):
        ("daily.kubernetes.ledger_privileged_containers", "high", "Privileged containers in the ledger namespace"),
}

# Display scopes are intentionally coarse. Resource identifiers stay in private scan evidence.
SCOPES = {
    "daily.aws.eks.public_endpoint": "eks-cluster",
    "aws.eks.logging": "eks-cluster",
    "daily.aws.s3.backup_public_access_block": "backup-bucket",
    "daily.aws.s3.backup_default_encryption": "backup-bucket",
    "daily.aws.s3.evidence_public_access_block": "evidence-bucket",
    "daily.aws.s3.evidence_default_encryption": "evidence-bucket",
    "daily.kubernetes.ledger_privileged_containers": "ledger-pods",
}

for namespace in json.loads(Path(__file__).with_name("posture-namespaces.json").read_text()):
    if namespace != "ledger":
        finding_id = f"daily.kubernetes.{namespace}_privileged_containers"
        CHECKS[(f"kubernetes-{namespace}", "core_minimize_privileged_containers")] = (
            finding_id, "high", f"Privileged containers in the {namespace} namespace",
        )
        SCOPES[finding_id] = f"namespace:{namespace}"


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


def cis_evidence(mapping, results):
    """Project reviewed mappings. A clean measured subset is partial until all required scopes pass."""
    measurements = {
        (check, SCOPES[CHECKS[target, check][0]]): (passed, failed)
        for (target, check), (passed, failed) in results.items()
    }
    rows = []
    seen = set()
    for entry in mapping:
        identity = entry["benchmark"], entry["control"]
        targets = {(item["check"], item["scope"]) for item in entry["targets"]}
        if identity in seen or not targets:
            raise ValueError("invalid CIS mapping")
        seen.add(identity)
        checks = [measurements[target] for target in targets if target in measurements]
        if any(failed for _, failed in checks):
            status = "fail"
        elif not checks:
            status = "unknown"
        elif len(checks) != len(targets) or entry["fullScope"] is not True:
            status = "partial"
        else:
            status = "pass"
        rows.append({"benchmark": identity[0], "control": identity[1], "status": status,
                     "measured": len(checks), "expected": len(targets)})
    return rows


def project(results, finished, reviewed, digest, previous=None):
    """Build the daily document. `digest` identifies the review, `previous` is the last daily document."""
    baseline = by_id(reviewed)
    before = by_id(previous) if previous else {}
    if previous and instant(previous) >= instant(reviewed):
        prior = before
    else:  # first projection, or a later review: it decides which of its own findings were open
        prior = baseline | {key: item for key, item in before.items() if key.startswith(DAILY_ONLY)}
    if previous and previous["review"]["sha256"] != digest:  # newer or republished: its triage wins
        for key in prior.keys() & baseline.keys():
            if baseline[key].get("triage"):
                prior[key] = prior[key] | {field: baseline[key].get(field) for field in ("triage", "triagedIn")}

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
        if item["firstSeen"] == finished.isoformat():  # also when the same scan is projected again
            new.append(item)
    remeasured = {key for key, _, _ in CHECKS.values()}
    carried = [{**item, "carried": True} for key, item in baseline.items() if key not in remeasured]
    active = sorted(active + carried, key=lambda item: (SEVERITY_ORDER.get(item["severity"], 2), item["id"]))
    return {
        "run": finished.strftime("%Y%m%dT%H%M%SZ"), "finished": finished.isoformat(),
        "active": len(active), "findings": new, "activeFindings": active,
        # The scan cannot derive these. The console shows them with the date of the review.
        "unverified": reviewed["unverified"], "cis": reviewed["cis"], "fixes": reviewed["fixes"],
        "coverage": [
            {"check": check, "scope": SCOPES[CHECKS[provider, check][0]], "passed": passed, "failed": failed}
            for (provider, check), (passed, failed) in results.items()
        ],
        "cisEvidence": cis_evidence(reviewed.get("cisMappings", CIS_MAPPINGS), results),
        "review": {"run": reviewed["run"], "finished": reviewed["finished"], "sha256": digest,
                   "carried": len(carried), "measuredChecks": len(results)},
    }


def latest_complete(s3, bucket):
    """Newest complete run: (counts, finished), or None."""
    objects = []
    for page in s3.get_paginator("list_objects_v2").paginate(Bucket=bucket, Prefix="reports/"):
        objects += [item for item in page.get("Contents", []) if item["Key"].endswith("/summary.json")]
    # The scan writes summary.json last, so its timestamp is the end of the run.
    for item in sorted(objects, key=lambda entry: entry["LastModified"], reverse=True):
        finished = item["LastModified"].astimezone(timezone.utc)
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
        by_id(previous), instant(previous), previous["review"]["sha256"]
        return previous
    except (KeyError, TypeError, ValueError, AttributeError):
        print("Rebuilding an unreadable daily overview")
        return None


def refresh(latest, secret, observe_platform=None, project_catalog=None):
    """Return the merge patch for the overview Secret, or None when there is nothing newer."""
    data = secret["data"]
    reviewed = decode(data, REVIEWED_KEY)
    previous = usable_previous(data)
    digest = hashlib.sha256(base64.b64decode(data[REVIEWED_KEY])).hexdigest()
    # A changed review needs a new projection, even of a scan that was already used.
    projected = previous is not None and previous["review"]["sha256"] == digest
    if latest is None or latest[1] <= instant(previous if projected else reviewed):
        return None
    document = project(*latest, reviewed, digest, previous)
    if project_catalog is not None:
        catalog = project_catalog(latest[0], document["cisEvidence"])
        document["cisEvidence"] = catalog["rows"]
        document["missingCisCatalogs"] = catalog["missingCatalogs"]
    if observe_platform is not None:
        document["platformEvidence"] = observe_platform()
    body = json.dumps(document, ensure_ascii=False).encode()
    if len(body) > MAX_BYTES:
        raise ValueError("overview is too large")
    return {
        # Refuses the write when somebody published a review in the meantime.
        "metadata": {"resourceVersion": secret["metadata"]["resourceVersion"]},
        "data": {DAILY_KEY: base64.b64encode(body).decode()},
    }


def kubernetes_api(path, method="GET", patch=None):
    account = Path("/var/run/secrets/kubernetes.io/serviceaccount")
    request = urllib.request.Request(
        "https://kubernetes.default.svc" + path, method=method,
        data=None if patch is None else json.dumps(patch).encode(),
        headers={"Authorization": "Bearer " + (account / "token").read_text().strip(),
                 "Content-Type": "application/merge-patch+json"},
    )
    context = ssl.create_default_context(cafile=str(account / "ca.crt"))
    with urllib.request.urlopen(request, context=context, timeout=15) as response:
        return json.load(response)


def secret_api(method="GET", patch=None):
    return kubernetes_api(os.environ["OVERVIEW_PATH"], method, patch)


def platform_evidence():
    from posture_platform import observe

    return observe(kubernetes_api)


def bundled_cis_evidence(results, scoped):
    from posture_cis_catalog import installed_catalogs, project_catalogs

    return project_catalogs(results, scoped, installed_catalogs())


def main():
    try:
        import boto3
        latest = latest_complete(boto3.client("s3"), os.environ["REPORT_BUCKET"])
        patch = refresh(latest, secret_api(), platform_evidence, bundled_cis_evidence)
        if patch is not None:
            secret_api("PATCH", patch)
    except Exception as error:  # AWS and Kubernetes messages name accounts and resources
        print(f"Overview not updated: {type(error).__name__}")
        return 1
    print("Overview updated" if patch else "Nothing newer to publish; the overview is unchanged")
    if latest is None or datetime.now(timezone.utc) - latest[1] > MAX_SCAN_AGE:
        print("No complete scan in the last 48 hours")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
