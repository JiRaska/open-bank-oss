"""Offline tests for the daily posture overview projection."""

import base64
import contextlib
import hashlib
import importlib.util
import io
import json
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest.mock import MagicMock, patch

STACK = Path(__file__).resolve().parents[1] / "aws/envs/sandbox-platform"


def load(name):
    spec = importlib.util.spec_from_file_location(f"stack_{name}", STACK / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    with patch.dict(sys.modules, {"boto3": MagicMock()}):
        spec.loader.exec_module(module)
    return module


subject = load("posture_overview")
platform = load("posture_platform")
REVIEW_TIME = datetime(2026, 1, 1, 12, tzinfo=timezone.utc)
MAPPED = "aws.eks.logging"
WIDE = "cis.kubernetes.core_minimize_privileged_containers"


def finding(key, triage="reviewed text"):
    return {"id": key, "title": key, "severity": "medium", "fact": "reviewed fact", "triage": triage,
            "firstSeen": "2026-01-01T00:00:00+00:00", "triagedIn": "20260101T000000Z"}


def review(*keys, at=REVIEW_TIME):
    return {"run": at.strftime("%Y%m%dT%H%M%SZ"), "finished": at.isoformat(), "active": len(keys), "unverified": 7,
            "findings": [], "activeFindings": [finding(key) for key in keys],
            "cis": [{"title": "CIS"}], "fixes": [{"id": "fix"}]}


def summary(*failing):
    result = {}
    for provider, check in subject.CHECKS:
        entry = result.setdefault(provider, {"complete": True, "checks": {}})
        entry["checks"][check] = {"PASS": 0, "FAIL": 1} if check in failing and provider != "aws-evidence-bucket" else {"PASS": 1, "FAIL": 0}
    return result


def digest(reviewed):
    return hashlib.sha256(json.dumps(reviewed).encode()).hexdigest()


def daily(reviewed, *failing, day=1, previous=None):
    return subject.project(subject.measured(summary(*failing)), REVIEW_TIME + timedelta(days=day), reviewed, digest(reviewed), previous)


def active(document):
    return {item["id"]: item for item in document["activeFindings"]}


class Bucket:
    def __init__(self, *runs):
        self.runs = {f"reports/{index}/summary.json": run for index, run in enumerate(runs)}

    def get_paginator(self, _):
        return self

    def paginate(self, **_):
        raw = {"Key": "reports/0/aws.ocsf.json", "LastModified": REVIEW_TIME + timedelta(days=99)}
        return [{"Contents": [raw]}, {"Contents": [{"Key": key, "LastModified": at} for key, (at, _) in self.runs.items()]}]

    def get_object(self, Bucket, Key):
        body = self.runs[Key][1]
        return {"Body": io.BytesIO(body if isinstance(body, bytes) else json.dumps(body).encode())}


def secret(**documents):
    names = {"reviewed": subject.REVIEWED_KEY, "daily": subject.DAILY_KEY}
    return {"metadata": {"resourceVersion": "41"}, "data": {
        names[key]: base64.b64encode(value if isinstance(value, bytes) else json.dumps(value).encode()).decode()
        for key, value in documents.items()}}


def refresh(bucket, stored):
    with contextlib.redirect_stdout(io.StringIO()):
        result = subject.refresh(subject.latest_complete(bucket, "bucket"), stored)
    return result and json.loads(base64.b64decode(result["data"][subject.DAILY_KEY]))


class Completeness(unittest.TestCase):
    def test_reads_exactly_the_checks_the_scan_runs(self):
        scan = load("prowler")
        expected = {(target, check) for target, _, checks, _ in scan.scan_targets("region", "backup", "evidence", "eks") for check in checks}
        self.assertEqual(expected, set(subject.CHECKS))

    def test_same_check_on_two_buckets_preserves_independent_outcomes(self):
        check = "s3_bucket_default_encryption"
        results = subject.measured(summary(check))
        self.assertEqual((0, 1), results["aws-backup-bucket", check])
        self.assertEqual((1, 0), results["aws-evidence-bucket", check])

    def test_any_gap_makes_the_run_incomplete(self):
        self.assertIsNotNone(subject.measured(summary()))
        check = "s3_bucket_default_encryption"
        gaps = {
            "provider failed": lambda s: s["aws-backup-bucket"].update(complete=False),
            "provider missing": lambda s: s.pop("kubernetes"),
            "platform namespace missing": lambda s: s.pop("kubernetes-iam"),
            "check missing": lambda s: s["aws-backup-bucket"]["checks"].pop(check),
            "check without a result": lambda s: s["aws-backup-bucket"]["checks"].update({check: {"PASS": 0, "FAIL": 0}}),
            "count missing": lambda s: s["aws-backup-bucket"]["checks"].update({check: {"PASS": 1}}),
            "count is not a number": lambda s: s["aws-backup-bucket"]["checks"].update({check: {"PASS": "1", "FAIL": 0}}),
        }
        for name, damage in gaps.items():
            with self.subTest(name):
                broken = summary()
                damage(broken)
                self.assertIsNone(subject.measured(broken))
        self.assertIsNone(subject.measured([]))


class PlatformAndCisEvidence(unittest.TestCase):
    def test_platform_checks_distinguish_config_status_and_missing_evidence(self):
        now = datetime(2026, 12, 28, tzinfo=timezone.utc)
        resources = {
            "keycloak": {"spec": {"template": {"spec": {"containers": [{
                "name": "keycloak", "env": [
                    {"name": "KC_HTTPS_CERTIFICATE_FILE", "value": "/tls/cert"},
                    {"name": "KC_HTTPS_CERTIFICATE_KEY_FILE", "value": "/tls/key"},
                ],
            }]}}}},
            "openbank-cluster": {"spec": {"kafka": {
                "listeners": [{"tls": True, "authentication": {"type": "scram-sha-512"}}],
                "authorization": {"type": "simple"},
                "config": {"allow.everyone.if.no.acl.found": "false"},
            }}},
            "openbao": {},
            "ledger-db": {"status": {"lastSuccessfulBackup": (now - timedelta(hours=31)).isoformat()}},
        }
        evidence = platform.observe(lambda path: resources.get(path.rsplit("/", 1)[-1]), now)
        self.assertEqual(evidence["observedAt"], now.isoformat())
        self.assertEqual({row["check"]: row["status"] for row in evidence["checks"]}, {
            "keycloak.https_config": "pass",
            "kafka.mtls_listeners": "fail",
            "kafka.acl_default_deny": "pass",
            "openbao.chart_tls": "unknown",
            "cnpg.ledger_backup_freshness": "fail",
            "keycloak.live_role_drift": "unknown",
            "kafka.ui_acl_policy": "unknown",
            "kafka.fleet_acl_policy": "unknown",
            "cnpg.ledger_restore_drill": "unknown",
            "openbao.audit_device_inventory": "unknown",
        })
        self.assertNotIn("/tls/", json.dumps(evidence))

    def test_live_keycloak_role_drift_requires_two_fresh_realm_comparisons(self):
        now = datetime(2026, 12, 28, tzinfo=timezone.utc)
        realms = ("openbank", "openbank-customers")
        report = {"scannedAt": now.isoformat(),
                  "realms": {realm: {"status": "checked", "inSync": True} for realm in realms},
                  "userRoleParity": {"realms": {realm: dict.fromkeys((
                      "overGranted", "underGranted", "privilegedServiceAccountDrift",
                      "undeclaredServiceAccountGrants", "uncheckedPrincipals",
                  ), []) | {"status": "checked"} for realm in realms}}}
        def document():
            return {"data": {"keycloak-realm-drift.json": json.dumps(report)}}
        self.assertIs(platform.keycloak_roles(document(), now), True)
        report["userRoleParity"]["realms"]["openbank"]["overGranted"] = ["unexpected"]
        self.assertIs(platform.keycloak_roles(document(), now), False)
        self.assertIsNone(platform.keycloak_roles(document(), now + timedelta(days=3)))

    def test_kafka_ui_acl_requires_a_reconciled_user_and_rejects_writes(self):
        rule = {"resource": {"type": "topic", "name": "openbank.", "patternType": "prefix"},
                "operations": ["Read"]}
        document = {"metadata": {"generation": 2}, "status": {"observedGeneration": 1,
                    "conditions": [{"type": "Ready", "status": "True"}]},
                    "spec": {"authorization": {"acls": [rule]}}}
        self.assertIsNone(platform.kafka_ui_acl(document, None))
        document["status"]["observedGeneration"] = 2
        self.assertIs(platform.kafka_ui_acl(document, None), True)
        rule["operations"].append("Write")
        self.assertIs(platform.kafka_ui_acl(document, None), False)

    def test_kafka_fleet_acl_counts_ready_unknown_and_excessive_grants(self):
        def user(cluster, generation, op):
            return {"metadata": {"labels": {"strimzi.io/cluster": cluster}, "generation": generation},
                    "spec": {"authorization": {"type": "simple", "acls": [
                        {"resource": {"type": "topic", "name": "*"}, "operations": [op]}]}},
                    "status": {"observedGeneration": 1, "conditions": [{"type": "Ready", "status": "True"}]}}
        document = {"kind": "KafkaUserList", "items": [
            user("openbank-cluster", 1, "Describe"), user("openbank-cluster", 2, "Read"),
            user("openbank-cluster", 1, "Write"), user("another-cluster", 1, "Write"),
        ]}
        self.assertEqual({"passed": 1, "failed": 1, "unknown": 1}, platform.kafka_fleet_acl(document, None))
        document["metadata"] = {"continue": "truncated"}
        self.assertIsNone(platform.kafka_fleet_acl(document, None))

    def test_cis_catalog_includes_unmeasured_requirements_and_reports_absent_editions(self):
        catalog = load("posture_cis_catalog")
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            (folder / "aws").mkdir()
            (folder / "aws/cis_7.0_aws.json").write_text(json.dumps({"Name": "CIS Amazon Web Services Foundations Benchmark v7.1.0", "Requirements": {
                "3.1.4": {"Checks": ["s3_bucket_level_public_access_block"]},
                "3.1.5": {"Checks": []},
                "3.2.1": {"Checks": ["rds_instance_storage_encrypted"]},
            }}))
            negative = {("aws-backup-bucket", "s3_bucket_level_public_access_block"): (0, 1)}
            result = catalog.project_catalogs(negative, [], folder)
            self.assertEqual({"3.1.4": "fail", "3.1.5": "unknown", "3.2.1": "unknown"},
                             {row["control"]: row["status"] for row in result["rows"]})
            self.assertIn("CIS GitHub Benchmark v1.2.0", result["missingCatalogs"])

    def test_restore_receipt_requires_verified_balance_cleanup_rto_and_freshness(self):
        now = datetime(2026, 12, 28, tzinfo=timezone.utc)
        receipt = {"schema_version": 1, "workflow_path": ".github/workflows/dr-restore-verify.yml",
                   "recorded_at": now.isoformat(), "result": "verified-ledger-restore",
                   "restore_verified": True, "namespace_deleted": True, "rto_target_met": True,
                   "restore_check_seconds": 600, "rto_target_seconds": 1800,
                   "checks": ["restored_database_ready", "ledger_ready", "trial_balance_verified", "namespace_deleted"]}
        def document():
            return {"data": {"receipt.json": json.dumps(receipt)}}
        self.assertIs(platform.cnpg_restore(document(), now), True)
        self.assertIsNone(platform.cnpg_restore(document(), now + timedelta(days=101)))
        receipt["checks"].remove("trial_balance_verified")
        self.assertIs(platform.cnpg_restore(document(), now), False)

    def test_audit_inventory_status_handles_envelopes_and_rejects_malformed_results(self):
        audit = load("posture_openbao_audit")
        with patch.object(audit, "ACCOUNT") as account:
            account.__truediv__.return_value.read_text.return_value = "jwt"
            for payload, expected in (({"data": {}}, "fail"), ({"file/": {"type": "file"}}, "pass")):
                call = MagicMock(side_effect=[{"auth": {"client_token": "short-lived"}}, payload])
                self.assertEqual(expected, audit.evaluate(call))
                self.assertEqual("https://openbao-active.vault.svc:8200/v1/sys/audit", call.call_args.args[0])
            invalid = MagicMock(side_effect=[{"auth": {"client_token": "short-lived"}}, {"data": []}])
            with self.assertRaises(ValueError):
                audit.evaluate(invalid)

    def test_permission_failure_stays_unknown(self):
        def forbidden(_path):
            raise OSError("permission denied")
        self.assertTrue(all(row["status"] == "unknown" for row in platform.observe(forbidden)["checks"]))

    def test_cis_projection_keeps_a_clean_subset_partial_and_surfaces_failures(self):
        review_document = review()
        positive = daily(review_document)["cisEvidence"][0]
        self.assertEqual(("partial", 2, 3), (positive["status"], positive["measured"], positive["expected"]))
        negative = daily(review_document, "s3_bucket_level_public_access_block")["cisEvidence"][0]
        self.assertEqual("fail", negative["status"])
        self.assertEqual("unknown", subject.cis_evidence(subject.CIS_MAPPINGS, {})[0]["status"])
        kube = daily(review_document)["cisEvidence"][1]
        self.assertEqual(("5.2.2", "partial", 8), (kube["control"], kube["status"], kube["measured"]))


class Projection(unittest.TestCase):
    def test_a_check_outside_the_scan_stays_open_and_is_marked_as_carried(self):
        document = daily(review(MAPPED, "github.sample"))
        self.assertEqual({"github.sample"}, set(active(document)))
        self.assertTrue(active(document)["github.sample"]["carried"])
        self.assertEqual(1, document["review"]["carried"])

    def test_a_measured_finding_is_not_marked_as_carried(self):
        item = active(daily(review(MAPPED), "eks_control_plane_logging_all_types_enabled"))[MAPPED]
        self.assertNotIn("carried", item)
        self.assertIn("1 of 1", item["fact"])

    def test_a_pass_in_one_namespace_does_not_close_the_cluster_wide_finding(self):
        self.assertIn(WIDE, active(daily(review(WIDE))))

    def test_public_endpoint_check_does_not_close_the_reviewed_ipv4_finding(self):
        item = active(daily(review("aws.eks.public_ipv4")))["aws.eks.public_ipv4"]
        self.assertTrue(item["carried"])

    def test_coverage_includes_passing_checks_and_their_bounded_scope(self):
        document = daily(review(), "s3_bucket_default_encryption")
        self.assertEqual(len(subject.CHECKS), len(document["coverage"]))
        rows = {(row["check"], row["scope"]): row for row in document["coverage"]}
        self.assertEqual(
            {"check": "s3_bucket_default_encryption", "scope": "backup-bucket", "passed": 0, "failed": 1},
            rows["s3_bucket_default_encryption", "backup-bucket"],
        )
        self.assertEqual(1, rows["core_minimize_privileged_containers", "ledger-pods"]["passed"])
        self.assertEqual("ledger-pods", rows["core_minimize_privileged_containers", "ledger-pods"]["scope"])

    def test_triage_follows_only_the_same_key(self):
        document = daily(review(MAPPED), "eks_control_plane_logging_all_types_enabled", "eks_cluster_not_publicly_accessible")
        self.assertEqual("reviewed text", active(document)[MAPPED]["triage"])
        untriaged = active(document)["daily.aws.eks.public_endpoint"]
        self.assertIsNone(untriaged["triage"])
        self.assertIsNone(untriaged["triagedIn"])
        self.assertEqual(["daily.aws.eks.public_endpoint"], [item["id"] for item in document["findings"]])

    def test_a_reopened_finding_is_new_and_loses_the_old_triage(self):
        check, reviewed = "eks_control_plane_logging_all_types_enabled", review(MAPPED)
        closed = daily(reviewed)
        reopened = daily(reviewed, check, day=2, previous=closed)
        self.assertIsNone(active(reopened)[MAPPED]["triage"])
        self.assertEqual(reopened["finished"], active(reopened)[MAPPED]["firstSeen"])
        self.assertEqual(1, len(reopened["findings"]))
        still_open = daily(reviewed, check, day=3, previous=reopened)
        self.assertEqual([], still_open["findings"])
        self.assertEqual(reopened["finished"], active(still_open)[MAPPED]["firstSeen"])

    def test_a_newer_review_supplies_triage_without_resetting_daily_only_findings(self):
        logging, bucket = "eks_control_plane_logging_all_types_enabled", "s3_bucket_default_encryption"
        first = daily(review(), logging, bucket)
        newer = review(MAPPED, at=REVIEW_TIME + timedelta(days=2))
        document = daily(newer, logging, bucket, day=3, previous=first)
        self.assertEqual("reviewed text", active(document)[MAPPED]["triage"])
        self.assertEqual(first["finished"], active(document)["daily.aws.s3.backup_default_encryption"]["firstSeen"])
        self.assertEqual([], document["findings"])

    def test_triage_added_to_the_review_reaches_measured_findings(self):
        bucket, key = "s3_bucket_default_encryption", "daily.aws.s3.backup_default_encryption"
        first = daily(review(), bucket)
        for at in (REVIEW_TIME, REVIEW_TIME + timedelta(days=2)):  # republished, and newer
            with self.subTest(at):
                item = active(daily(review(key, at=at), bucket, day=3, previous=first))[key]
                self.assertEqual("reviewed text", item["triage"])
                self.assertEqual(first["finished"], item["firstSeen"])
        triaged = daily(review(key), bucket, day=2, previous=first)
        untriaged = {**review(key), "activeFindings": [finding(key, triage=None)]}
        self.assertEqual("reviewed text", active(daily(untriaged, bucket, day=3, previous=triaged))[key]["triage"])

    def test_orders_critical_before_high_before_the_rest(self):
        reviewed = review("a", "b", "c")
        for item, severity in zip(reviewed["activeFindings"], ("medium", "high", "critical")):
            item["severity"] = severity
        self.assertEqual(["c", "b", "a"], [item["id"] for item in daily(reviewed)["activeFindings"]])

    def test_sections_the_scan_cannot_derive_keep_the_review_date(self):
        reviewed = review("github.sample")
        document = daily(reviewed, day=5)
        self.assertEqual([reviewed[key] for key in ("cis", "fixes", "unverified")],
                         [document[key] for key in ("cis", "fixes", "unverified")])
        self.assertEqual(reviewed["finished"], document["review"]["finished"])
        self.assertNotEqual(document["finished"], document["review"]["finished"])

    def test_refuses_a_review_whose_list_and_count_disagree(self):
        with self.assertRaises(ValueError):
            daily({**review(MAPPED), "active": 2})


class Publication(unittest.TestCase):
    day = staticmethod(lambda number: REVIEW_TIME + timedelta(days=number))

    def test_publishes_beside_the_review_and_guards_against_a_concurrent_write(self):
        latest = subject.latest_complete(Bucket((self.day(1), summary())), "bucket")
        result = subject.refresh(latest, secret(reviewed=review(MAPPED)))
        self.assertEqual([subject.DAILY_KEY], list(result["data"]))
        self.assertEqual("41", result["metadata"]["resourceVersion"])

    def test_an_incomplete_run_changes_nothing(self):
        broken = summary()
        broken["aws-backup-bucket"]["complete"] = False
        for body in (broken, b"not json"):
            self.assertIsNone(refresh(Bucket((self.day(1), body)), secret(reviewed=review(MAPPED))))

    def test_falls_back_to_the_last_complete_run_with_its_own_date(self):
        broken = summary()
        broken["kubernetes"]["complete"] = False
        document = refresh(Bucket((self.day(1), summary()), (self.day(2), broken)), secret(reviewed=review(MAPPED)))
        self.assertEqual(self.day(1).isoformat(), document["finished"])

    def test_a_run_that_is_not_newer_never_replaces_the_overview(self):
        reviewed = review(MAPPED)
        published = daily(reviewed, day=2)
        for day in (1, 2):
            self.assertIsNone(refresh(Bucket((self.day(day), summary())), secret(reviewed=reviewed, daily=published)))
        self.assertIsNone(refresh(Bucket((self.day(-1), summary())), secret(reviewed=reviewed)))

    def test_projects_the_same_scan_again_for_a_review_published_later(self):
        check = "eks_control_plane_logging_all_types_enabled"
        bucket = Bucket((self.day(1), summary(check)))
        published = refresh(bucket, secret(reviewed=review()))
        later = review(MAPPED, "github.sample", at=self.day(1) - timedelta(minutes=5))
        document = refresh(bucket, secret(reviewed=later, daily=published))
        self.assertIsNotNone(document)
        self.assertEqual({MAPPED, "github.sample"}, set(active(document)))
        self.assertEqual(digest(later), document["review"]["sha256"])
        self.assertIsNone(refresh(bucket, secret(reviewed=later, daily=document)))

    def test_a_run_without_a_recent_complete_scan_is_not_a_success(self):
        now = datetime.now(timezone.utc)
        reviewed = review(MAPPED, at=now - timedelta(days=9))
        broken = summary()
        broken["aws-backup-bucket"]["complete"] = False
        cases = (((now - timedelta(hours=47), summary()),), 0), (((now - timedelta(hours=49), summary()),), 1), \
            (((now - timedelta(hours=49), summary()), (now, broken)), 1), ((), 1)
        for runs, expected in cases:
            with self.subTest(runs=len(runs), expected=expected):
                boto3 = MagicMock()
                boto3.client.return_value = Bucket(*runs)
                api = MagicMock(return_value=secret(reviewed=reviewed))
                with patch.dict(sys.modules, {"boto3": boto3}), patch.object(subject, "secret_api", api), \
                        patch.object(subject, "platform_evidence", return_value={"checks": []}), \
                        patch.object(subject, "bundled_cis_evidence", return_value={"rows": [], "missingCatalogs": []}), \
                        patch.dict("os.environ", {"REPORT_BUCKET": "bucket"}), contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(expected, subject.main())
                self.assertEqual(2 if runs else 1, api.call_count)  # an old complete scan is still published

    def test_rebuilds_an_unreadable_daily_overview_but_never_guesses_a_review(self):
        bucket = Bucket((self.day(1), summary()))
        self.assertIsNotNone(refresh(bucket, secret(reviewed=review(MAPPED), daily=b"{}")))
        with self.assertRaises(KeyError):
            refresh(bucket, secret(daily=daily(review(MAPPED))))

    def test_refuses_an_overview_the_console_would_reject(self):
        reviewed = review(MAPPED) | {"cis": ["x" * subject.MAX_BYTES]}
        with self.assertRaises(ValueError):
            refresh(Bucket((self.day(1), summary())), secret(reviewed=reviewed))

    def test_a_failure_logs_no_identifiers(self):
        output = io.StringIO()
        with patch.dict(sys.modules, {"boto3": MagicMock()}), contextlib.redirect_stdout(output), \
                patch.dict("os.environ", {"REPORT_BUCKET": "bucket"}), \
                patch.object(subject, "secret_api", side_effect=RuntimeError("arn:aws:iam::sample")):
            self.assertEqual(1, subject.main())
        self.assertEqual("Overview not updated: RuntimeError\n", output.getvalue())


if __name__ == "__main__":
    unittest.main()
