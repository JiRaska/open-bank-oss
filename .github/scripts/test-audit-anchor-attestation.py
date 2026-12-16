#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Regression tests for the live audit-anchor attestation path (PR #18968)."""

import base64
import importlib.util
import json
import os
import pathlib
import stat
import subprocess
import tempfile
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
VERIFIER = ROOT / ".github/scripts/verify-audit-anchors.py"
WRAPPER = ROOT / ".github/scripts/run-audit-anchor-verification.sh"
WORKFLOW = ROOT / ".github/workflows/audit-anchor-attestation.yml"

spec = importlib.util.spec_from_file_location("verify_audit_anchors", VERIFIER)
verifier = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verifier)


def signed_anchor(private_key, key_id, signed_at, count, last_entry_id=None, last_record_hash=None):
    signed_instant = verifier.parse_instant(signed_at)
    last_entry_id = last_entry_id or f"entry-{count}"
    last_record_hash = last_record_hash or "ab" * 32
    digest = verifier.anchor_digest(
        last_entry_id, last_record_hash, count, "INTACT", signed_instant
    )
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec

    signature = private_key.sign(digest.encode("ascii"), ec.ECDSA(hashes.SHA256()))
    return {
        "lastEntryId": last_entry_id,
        "lastRecordHash": last_record_hash,
        "chainedCount": count,
        "chainStatus": "INTACT",
        "anchorDigest": digest,
        "signature": base64.b64encode(signature).decode("ascii"),
        "keyId": key_id,
        "signedAt": signed_at,
    }


class VerifierRegressionTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import ec

        cls.old_key = ec.generate_private_key(ec.SECP256R1())
        cls.new_key = ec.generate_private_key(ec.SECP256R1())
        cls.old_id = "arn:aws:kms:eu-north-1:000000000000:key/old"
        cls.new_id = "arn:aws:kms:eu-north-1:000000000000:key/new"
        cls.public_keys = {}
        for key_id, private_key in ((cls.old_id, cls.old_key), (cls.new_id, cls.new_key)):
            cls.public_keys[key_id] = private_key.public_key().public_bytes(
                encoding=serialization.Encoding.PEM,
                format=serialization.PublicFormat.SubjectPublicKeyInfo,
            ).decode("ascii")

    def test_sequence_is_checked_across_key_rotation(self):
        anchors = [
            signed_anchor(self.old_key, self.old_id, "2026-12-15T10:00:00Z", 10000),
            signed_anchor(self.new_key, self.new_id, "2026-12-15T11:00:00Z", 10),
        ]
        findings, code = verifier.run(anchors, None, None, public_keys=self.public_keys)
        self.assertEqual(verifier.EXIT_TAMPERED, code)
        self.assertIn("ANCHOR SEQUENCE WENT BACKWARDS", " ".join(findings.rejections))

    def test_valid_rotation_still_verifies_with_independent_keys(self):
        anchors = [
            signed_anchor(self.old_key, self.old_id, "2026-12-15T10:00:00Z", 10000),
            signed_anchor(self.new_key, self.new_id, "2026-12-15T11:00:00Z", 10001),
        ]
        _, code = verifier.run(anchors, None, None, public_keys=self.public_keys)
        self.assertEqual(verifier.EXIT_VERIFIED, code)

    def test_equal_count_divergent_head_is_tampered_with_valid_signatures(self):
        original = signed_anchor(self.old_key, self.old_id, "2026-12-15T10:00:00Z", 1)
        variants = {
            "different entry id": ("entry-other", "ab" * 32),
            "different record hash": ("entry-1", "cd" * 32),
            "different entry id and record hash": ("entry-other", "cd" * 32),
        }
        for name, (entry_id, record_hash) in variants.items():
            with self.subTest(name=name):
                divergent = signed_anchor(
                    self.old_key,
                    self.old_id,
                    "2026-12-15T11:00:00Z",
                    1,
                    last_entry_id=entry_id,
                    last_record_hash=record_hash,
                )
                findings, code = verifier.run(
                    [original, divergent], None, None, public_keys=self.public_keys
                )
                self.assertEqual(2, findings.verified, "both anchors must have valid signatures")
                self.assertEqual(verifier.EXIT_TAMPERED, code)
                self.assertIn("EQUAL-COUNT ANCHOR HEAD DIVERGED", " ".join(findings.rejections))

    def test_equal_count_divergent_head_is_tampered_across_key_rotation(self):
        anchors = [
            signed_anchor(self.old_key, self.old_id, "2026-12-15T10:00:00Z", 1),
            signed_anchor(
                self.new_key,
                self.new_id,
                "2026-12-15T11:00:00Z",
                1,
                last_entry_id="entry-other",
                last_record_hash="cd" * 32,
            ),
        ]
        findings, code = verifier.run(anchors, None, None, public_keys=self.public_keys)
        self.assertEqual(2, findings.verified, "both generations must have valid signatures")
        self.assertEqual(verifier.EXIT_TAMPERED, code)
        self.assertIn("EQUAL-COUNT ANCHOR HEAD DIVERGED", " ".join(findings.rejections))

    def test_repeated_identical_checkpoint_still_verifies_across_key_rotation(self):
        anchors = [
            signed_anchor(self.old_key, self.old_id, "2026-12-15T10:00:00Z", 1),
            signed_anchor(self.new_key, self.new_id, "2026-12-15T11:00:00Z", 1),
        ]
        findings, code = verifier.run(anchors, None, None, public_keys=self.public_keys)
        self.assertEqual(2, findings.verified)
        self.assertEqual(verifier.EXIT_VERIFIED, code)

    def test_dual_anchor_is_unverifiable_until_ml_dsa_is_supported(self):
        anchor = signed_anchor(self.old_key, self.old_id, "2026-12-15T10:00:00Z", 1)
        anchor["mlDsaSignature"] = base64.b64encode(b"not-verified").decode("ascii")
        anchor["mlDsaKeyId"] = "arn:aws:kms:eu-north-1:000000000000:key/ml-dsa"
        findings, code = verifier.run(
            [anchor], self.public_keys[self.old_id], None, self.old_id
        )
        self.assertEqual(verifier.EXIT_UNVERIFIABLE, code)
        self.assertIn("ML-DSA", " ".join(findings.unverifiable))

    def test_stripped_dual_required_generation_is_unverifiable(self):
        anchor = signed_anchor(self.old_key, self.old_id, "2026-12-15T10:00:00Z", 1)
        findings, code = verifier.run(
            [anchor],
            self.public_keys[self.old_id],
            None,
            self.old_id,
            dual_required_key_ids={self.old_id},
        )
        self.assertEqual(verifier.EXIT_UNVERIFIABLE, code)
        self.assertIn("DUAL-REQUIRED", " ".join(findings.unverifiable))

    def test_valid_and_unsigned_anchors_never_aggregate_to_verified(self):
        valid = signed_anchor(self.old_key, self.old_id, "2026-12-15T10:00:00Z", 1)
        unsigned = signed_anchor(self.old_key, self.old_id, "2026-12-15T11:00:00Z", 2)
        unsigned["signature"] = None
        _, code = verifier.run(
            [valid, unsigned], self.public_keys[self.old_id], None, self.old_id
        )
        self.assertEqual(verifier.EXIT_UNVERIFIABLE, code)

    def test_malformed_anchor_exits_input_error_without_traceback(self):
        with tempfile.TemporaryDirectory() as tmp:
            export = pathlib.Path(tmp) / "anchors.json"
            export.write_text("[{}]", encoding="utf-8")
            result = subprocess.run(
                ["python3", str(VERIFIER), "--anchors", str(export)],
                capture_output=True,
                text=True,
                check=False,
            )
        self.assertEqual(verifier.EXIT_INPUT_ERROR, result.returncode)
        self.assertNotIn("Traceback", result.stderr)


class WrapperRegressionTest(unittest.TestCase):
    def run_wrapper(self, observed_exit):
        with tempfile.TemporaryDirectory() as tmp:
            out = pathlib.Path(tmp)
            (out / "anchors-attestation.json").write_text("[]", encoding="utf-8")
            (out / "public-key-manifest.json").write_text("{}", encoding="utf-8")
            (out / "dual-required-key-ids.json").write_text("[]", encoding="utf-8")
            fake = out / "fake-verifier"
            fake.write_text(f"#!/bin/sh\nexit {observed_exit}\n", encoding="utf-8")
            fake.chmod(fake.stat().st_mode | stat.S_IXUSR)
            env = os.environ.copy()
            env.update({
                "OUT_DIR": str(out),
                "PY": str(fake),
                "VERIFIER": "ignored",
                "AUDIT_SERVICE_BASE_URL": "https://audit-service.audit.svc:8443",
                "GITHUB_OUTPUT": str(out / "github-output"),
                "GITHUB_STEP_SUMMARY": str(out / "summary"),
            })
            result = subprocess.run(
                ["bash", str(WRAPPER)], env=env, capture_output=True, text=True, check=False
            )
            verdict = json.loads((out / "verdict.json").read_text(encoding="utf-8"))
            summary = (out / "summary").read_text(encoding="utf-8")
            return result, verdict, summary

    def test_every_unexpected_verifier_exit_is_input_error(self):
        expected = {0: "VERIFIED", 2: "TAMPERED", 3: "UNVERIFIABLE", 4: "INPUT_ERROR"}
        for observed in (0, 2, 3, 4, 1, 5, 126, 127, 139, 255):
            with self.subTest(observed=observed):
                result, verdict, summary = self.run_wrapper(observed)
                mapped = observed if observed in expected else 4
                self.assertEqual(mapped, result.returncode)
                self.assertEqual(expected[mapped], verdict["verdict"])
                self.assertEqual(mapped, verdict["verifier_exit"])
                self.assertEqual(observed, verdict["observed_verifier_exit"])
                self.assertIn(
                    f"**Verdict: {expected[mapped]}** (verifier exit {mapped}; observed {observed};",
                    summary,
                )

    def test_close_issue_requires_an_explicit_verified_output(self):
        text = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("needs.attest.outputs.verdict == 'VERIFIED'", text)

    def test_manual_dispatch_cannot_cancel_scheduled_attestation(self):
        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        triggers = workflow[True]
        self.assertIn("schedule", triggers)
        self.assertIn("workflow_dispatch", triggers)
        self.assertEqual(
            "audit-anchor-attestation-${{ github.ref }}-${{ github.event_name }}",
            workflow["concurrency"]["group"],
        )
        self.assertEqual(
            "${{ github.event_name == 'workflow_dispatch' }}",
            workflow["concurrency"]["cancel-in-progress"],
        )
        self.assertIn(
            "failure() && github.event_name == 'schedule'",
            WORKFLOW.read_text(encoding="utf-8"),
        )

    def test_wrapper_is_the_workflow_verification_entry_point(self):
        text = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("run-audit-anchor-verification.sh", text)
        self.assertNotIn("rank() {", text)


class DeploymentRegressionTest(unittest.TestCase):
    def test_sensitive_credentials_are_absent_from_workflow_and_external_action_env(self):
        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        sensitive = {
            "AUDIT_ANCHOR_ATTESTATION_CLIENT_ID",
            "AUDIT_ANCHOR_ATTESTATION_CLIENT_SECRET",
            "AUDIT_ANCHOR_ATTESTATION_MTLS_CERT",
            "AUDIT_ANCHOR_ATTESTATION_MTLS_KEY",
            "AUDIT_ANCHOR_ATTESTATION_MTLS_CA",
        }
        self.assertTrue(sensitive.isdisjoint(workflow.get("env", {})))
        for job in workflow["jobs"].values():
            for step in job.get("steps", []):
                if "uses" in step:
                    self.assertTrue(
                        sensitive.isdisjoint(step.get("env", {})),
                        f"external action {step['uses']} receives sensitive credentials",
                    )

    def test_sensitive_credentials_are_scoped_to_their_consuming_shell_steps(self):
        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        steps = {
            step.get("name"): step
            for step in workflow["jobs"]["attest"]["steps"]
        }
        expected = {
            "Materialize the CI-only mTLS identity": {
                "AUDIT_ANCHOR_ATTESTATION_MTLS_CERT",
                "AUDIT_ANCHOR_ATTESTATION_MTLS_KEY",
                "AUDIT_ANCHOR_ATTESTATION_MTLS_CA",
            },
            "Mint OIDC token (client_credentials)": {
                "AUDIT_ANCHOR_ATTESTATION_CLIENT_ID",
                "AUDIT_ANCHOR_ATTESTATION_CLIENT_SECRET",
            },
        }
        sensitive = set().union(*expected.values())
        for name, allowed in expected.items():
            step = steps[name]
            self.assertIn("run", step)
            self.assertEqual(allowed, sensitive & set(step.get("env", {})))
            for variable in allowed:
                self.assertIn(f'"${{{variable}:-}}"', step["run"])
        for name, step in steps.items():
            if name not in expected:
                self.assertTrue(sensitive.isdisjoint(step.get("env", {})), name)

    def test_aws_session_credentials_are_scoped_only_to_kms_shell_step(self):
        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        aws_credentials = {
            "AWS_ACCESS_KEY_ID": "aws-access-key-id",
            "AWS_SECRET_ACCESS_KEY": "aws-secret-access-key",
            "AWS_SESSION_TOKEN": "aws-session-token",
        }
        self.assertTrue(aws_credentials.keys().isdisjoint(workflow.get("env", {})))
        attest_steps = workflow["jobs"]["attest"]["steps"]
        steps = {step.get("name"): step for step in attest_steps}
        configure = steps["Configure read-only KMS credentials (GitHub OIDC)"]
        self.assertEqual("kms", configure.get("id"))
        self.assertIs(False, configure["with"].get("output-env-credentials"))
        self.assertIs(True, configure["with"].get("output-credentials"))
        fetch = steps["Fetch every trust anchor directly from AWS KMS"]
        self.assertIn("run", fetch)
        self.assertEqual(
            "${{ env.AUDIT_ANCHOR_ATTESTATION_AWS_REGION }}",
            fetch.get("env", {}).get("AWS_REGION"),
        )
        self.assertEqual(
            {
                name: f"${{{{ steps.kms.outputs.{output} }}}}"
                for name, output in aws_credentials.items()
            },
            {name: fetch.get("env", {}).get(name) for name in aws_credentials},
        )
        for job in workflow["jobs"].values():
            self.assertTrue(aws_credentials.keys().isdisjoint(job.get("env", {})))
            for step in job.get("steps", []):
                if step is not fetch:
                    self.assertTrue(
                        aws_credentials.keys().isdisjoint(step.get("env", {})),
                        f"AWS credentials leak into {step.get('name', step.get('uses'))}",
                    )
                if "uses" in step:
                    self.assertTrue(aws_credentials.keys().isdisjoint(step.get("env", {})))

    def test_workflow_uses_kms_trust_anchor_and_no_plaintext_examples(self):
        text = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("aws kms get-public-key", text)
        self.assertIn("id-token: write", text)
        self.assertNotIn("verification-key?keyId=", text)
        self.assertNotIn("http://audit-service", text)
        self.assertNotIn("http://keycloak", text)
        self.assertIn("--cacert", text)
        self.assertIn("--cert", text)
        self.assertIn("--key", text)

    def test_runner_network_edge_is_mtls_only(self):
        source = (ROOT / "openbank-infra/scripts/gen-network-policies.py").read_text(
            encoding="utf-8"
        )
        self.assertIn('("audit", "audit-service", 8443,', source)
        policy = (ROOT / "openbank-infra/gitops/components/audit/network-policies.yaml").read_text(
            encoding="utf-8"
        )
        runner_rule = policy.split("kubernetes.io/metadata.name: arc-runners", 1)[1]
        runner_ports = runner_rule.split("- from:", 1)[0]
        self.assertIn("port: 8443", runner_ports)
        self.assertNotIn("port: 8113", runner_ports)


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromModule(__import__(__name__))
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    print(f"SUBJECTS={result.testsRun}")
    raise SystemExit(0 if result.wasSuccessful() else 1)
