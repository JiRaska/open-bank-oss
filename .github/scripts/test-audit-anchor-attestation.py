#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Regression tests for the live audit-anchor attestation path (PR #18968)."""

import base64
import importlib.util
import copy
import datetime as dt
import json
import os
import pathlib
import stat
import subprocess
import sys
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

    def ml_dsa_keys(self, private_key=None):
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import mldsa

        private_key = private_key or mldsa.MLDSA87PrivateKey.generate()
        keys = dict(self.public_keys)
        keys[self.ml_id] = private_key.public_key().public_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        ).decode("ascii")
        return private_key, keys

    ml_id = "arn:aws:kms:eu-north-1:000000000000:key/ml-dsa"

    def dual(self, ml_key, signed_at="2026-12-15T10:00:00Z", count=1):
        anchor = signed_anchor(self.new_key, self.new_id, signed_at, count)
        anchor["mlDsaSignature"] = base64.b64encode(
            ml_key.sign(anchor["anchorDigest"].encode("ascii"))
        ).decode("ascii")
        anchor["mlDsaKeyId"] = self.ml_id
        return anchor

    def test_valid_dual_anchor_verifies_across_rotation_from_legacy(self):
        ml_key, keys = self.ml_dsa_keys()
        anchors = [
            signed_anchor(self.old_key, self.old_id, "2026-12-15T09:00:00Z", 1),
            self.dual(ml_key, "2026-12-15T10:00:00Z", 2),
        ]
        findings, code = verifier.run(
            anchors, None, None, public_keys=keys, dual_required_key_ids={self.new_id}
        )
        self.assertEqual(verifier.EXIT_VERIFIED, code, findings.rejections + findings.unverifiable)
        self.assertEqual(2, findings.verified)

    def test_dual_anchor_without_ml_dsa_public_key_is_unverifiable(self):
        ml_key, _ = self.ml_dsa_keys()
        findings, code = verifier.run(
            [self.dual(ml_key)], None, None, public_keys=self.public_keys
        )
        self.assertEqual(verifier.EXIT_UNVERIFIABLE, code)
        self.assertIn("mlDsaKeyId", " ".join(findings.unverifiable))

    def test_stripped_dual_required_generation_is_tampered(self):
        anchor = signed_anchor(self.old_key, self.old_id, "2026-12-15T10:00:00Z", 1)
        findings, code = verifier.run(
            [anchor], None, None, public_keys=self.public_keys,
            dual_required_key_ids={self.old_id},
        )
        self.assertEqual(verifier.EXIT_TAMPERED, code)
        self.assertIn("ML-DSA HALF MISSING", " ".join(findings.rejections))

    def test_ml_dsa_half_under_wrong_parameter_set_is_tampered(self):
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import mldsa

        ml65 = mldsa.MLDSA65PrivateKey.generate()
        anchor = signed_anchor(self.new_key, self.new_id, "2026-12-15T10:00:00Z", 1)
        anchor["mlDsaSignature"] = base64.b64encode(
            ml65.sign(anchor["anchorDigest"].encode("ascii"))
        ).decode("ascii")
        anchor["mlDsaKeyId"] = self.ml_id
        keys = dict(self.public_keys)
        keys[self.ml_id] = ml65.public_key().public_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        ).decode("ascii")
        findings, code = verifier.run([anchor], None, None, public_keys=keys)
        self.assertEqual(verifier.EXIT_TAMPERED, code)
        self.assertIn("NOT ML-DSA-87", " ".join(findings.rejections))

    def test_ml_dsa_half_reusing_the_classical_key_id_is_tampered(self):
        ml_key, keys = self.ml_dsa_keys()
        anchor = self.dual(ml_key)
        anchor["mlDsaKeyId"] = self.new_id
        findings, code = verifier.run([anchor], None, None, public_keys=keys)
        self.assertEqual(verifier.EXIT_TAMPERED, code)
        self.assertIn("MALFORMED DUAL ANCHOR", " ".join(findings.rejections))

    def test_dual_anchor_with_invalid_classical_half_is_tampered(self):
        ml_key, keys = self.ml_dsa_keys()
        anchor = self.dual(ml_key)
        keys[self.new_id] = keys[self.old_id]
        findings, code = verifier.run([anchor], None, None, public_keys=keys)
        self.assertEqual(verifier.EXIT_TAMPERED, code)
        self.assertIn("classical half", " ".join(findings.rejections))

    def test_unpinned_ml_dsa_key_is_tampered(self):
        ml_key, keys = self.ml_dsa_keys()
        anchor = self.dual(ml_key)
        findings, code = verifier.run([anchor], None, None, public_keys=keys,
                                      trusted_ml_dsa_key_ids={"arn:aws:kms:x:0:key/other"})
        self.assertEqual(verifier.EXIT_TAMPERED, code)
        self.assertIn("UNTRUSTED ML-DSA KEY", " ".join(findings.rejections))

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
            (out / "anchors-export.json").write_text("[]", encoding="utf-8")
            (out / "public-key-manifest.json").write_text("{}", encoding="utf-8")
            (out / "dual-required-key-ids.json").write_text("[]", encoding="utf-8")
            (out / "ml-dsa-trusted-key-ids.json").write_text("[]", encoding="utf-8")
            (out / "classical-trusted-key-ids.json").write_text("[]", encoding="utf-8")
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


class WorkflowPathTest(unittest.TestCase):
    """Runs the workflow's OWN export, fetch and verify steps, with only curl and aws mocked.

    The aws mock resolves an alias, an alias ARN and a bare id to the same key, as KMS does: that is
    what made relabelling keyId a working bypass. It logs every --key-id it is handed.
    """

    PREFIX = "arn:aws:kms:eu-north-1:000000000000:"
    CLASSICAL = PREFIX + "key/classical"
    LEGACY = PREFIX + "key/legacy"
    ML_DSA = PREFIX + "key/ml"
    STEPS = (
        "Export anchors over mTLS",
        "Fetch every trust anchor directly from AWS KMS",
        "Verify the live export",
    )

    @classmethod
    def setUpClass(cls):
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import ec, mldsa

        cls.keys = {
            "classical": ec.generate_private_key(ec.SECP256R1()),
            "legacy": ec.generate_private_key(ec.SECP256R1()),
            "ml": mldsa.MLDSA87PrivateKey.generate(),
        }
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.mock = pathlib.Path(tmp.name)
        for name, key in cls.keys.items():
            der = key.public_key().public_bytes(
                serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
            (cls.mock / f"{name}.b64").write_text(base64.b64encode(der).decode("ascii"))
        cls.write_mock("curl", """
            while [ $# -gt 0 ]; do [ "$1" = -o ] && cp "$FIXTURE" "$2"; shift; done
        """)
        cls.write_mock("aws", """
            printf '%s\\n' "$4" >> "$AWS_LOG"
            case "$4" in
              *key/ml) f=ml ;; *alias/audit|*classical) f=classical ;; *legacy) f=legacy ;;
              *) exit 254 ;;
            esac
            cat "$MOCK/$f.b64"
        """)
        workflow = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        cls.steps = {s.get("name"): s for s in workflow["jobs"]["attest"]["steps"]}

    @classmethod
    def write_mock(cls, name, body):
        path = cls.mock / name
        path.write_text("#!/bin/bash\n" + body, encoding="utf-8")
        path.chmod(0o755)

    def anchor(self, count, key="classical", key_id=None, dual=True):
        anchor = signed_anchor(
            self.keys[key], key_id or self.PREFIX + "key/" + key,
            f"2026-12-15T{count:02d}:00:00.123456Z", count)
        if dual:
            anchor["mlDsaSignature"] = base64.b64encode(
                self.keys["ml"].sign(anchor["anchorDigest"].encode("ascii"))).decode("ascii")
            anchor["mlDsaKeyId"] = self.ML_DSA
        return anchor

    @staticmethod
    def stripped(anchor, **changes):
        anchor = copy.deepcopy(anchor)
        anchor["mlDsaSignature"] = anchor["mlDsaKeyId"] = None
        anchor.update(changes)
        return anchor

    def attest(self, oldest_first, required=None):
        """(verdict, aws key ids requested, combined output, verdict.json)."""
        required = [self.CLASSICAL] if required is None else required
        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            out = tmp / "anchor-attestation"
            (tmp / "fixture").write_text(json.dumps(oldest_first[::-1]))  # the API is newest first
            env = dict(
                os.environ, PATH=f"{self.mock}:{os.environ['PATH']}", MOCK=str(self.mock),
                FIXTURE=str(tmp / "fixture"), AWS_LOG=str(tmp / "aws"), RUNNER_TEMP=str(tmp),
                OUT_DIR=str(out), TOKEN_FILE="unused", PY=sys.executable,
                AUDIT_SERVICE_BASE_URL="https://audit.test", GITHUB_ENV=str(tmp / "env"),
                GITHUB_OUTPUT=str(tmp / "output"), GITHUB_STEP_SUMMARY=str(tmp / "summary"),
                AUDIT_ANCHOR_ATTESTATION_DUAL_REQUIRED_KEY_IDS=json.dumps(required),
                AUDIT_ANCHOR_ATTESTATION_ML_DSA_KEY_IDS=json.dumps([self.ML_DSA]),
                AUDIT_ANCHOR_ATTESTATION_CLASSICAL_KEY_IDS=json.dumps(
                    [self.LEGACY, self.CLASSICAL]),
            )
            (tmp / "aws").touch()
            (tmp / "output").touch()
            log = ""
            for name in self.STEPS:
                result = subprocess.run(
                    ["bash", "-c", self.steps[name]["run"]], cwd=ROOT, env=env,
                    capture_output=True, text=True, check=False)
                log += result.stdout + result.stderr
                if result.returncode:
                    break
            verdicts = [l.split("=", 1)[1] for l in (tmp / "output").read_text().splitlines()
                        if l.startswith("verdict=")]
            document = out / "verdict.json"
            summary = tmp / "summary"
            log += summary.read_text() if summary.exists() else ""
            return (verdicts[-1] if verdicts else "", (tmp / "aws").read_text().splitlines(), log,
                    json.loads(document.read_text()) if document.exists() else {})

    def test_dual_window_verifies_and_reports_its_pins(self):
        window = [self.anchor(1, "legacy", dual=False), self.anchor(2), self.anchor(3)]
        verdict, requested, log, document = self.attest(window)
        self.assertEqual("VERIFIED", verdict, log)
        self.assertEqual({self.CLASSICAL, self.LEGACY, self.ML_DSA}, set(requested))
        self.assertEqual(
            (2, 1, 1, True),
            tuple(document[k] for k in ("classical_keys_pinned", "ml_dsa_keys_pinned",
                                        "dual_required_keys", "dual_enforcement")))

    def test_rewritten_key_id_is_tampered_before_any_aws_call(self):
        window = [self.anchor(1), self.anchor(2), self.anchor(3)]
        for key_id in (self.PREFIX + "alias/audit", "alias/audit", "classical",
                       "file:///etc/hostname", self.PREFIX + "key/unpinned",
                       self.CLASSICAL + "\n", "x-hmac", "", None):
            with self.subTest(key_id=key_id):
                verdict, requested, log, document = self.attest(
                    [self.stripped(a, keyId=key_id) for a in window])
                self.assertEqual("TAMPERED", verdict, log)
                self.assertEqual("TAMPERED", document["verdict"])
                self.assertEqual([], requested)

    def test_verifier_alone_rejects_a_rewritten_key_id(self):
        # Same inputs without the workflow's filter: the second, independent layer.
        for key_id, phrase in ((self.PREFIX + "alias/audit", "NOT AN IMMUTABLE KMS KEY ARN"),
                               ("alias/audit", "NOT AN IMMUTABLE KMS KEY ARN"),
                               ("classical", "NOT AN IMMUTABLE KMS KEY ARN"),
                               ("file:///etc/hostname", "NOT AN IMMUTABLE KMS KEY ARN"),
                               (self.CLASSICAL + "\n", "NOT AN IMMUTABLE KMS KEY ARN"),
                               (None, "NOT AN IMMUTABLE KMS KEY ARN"),
                               (self.PREFIX + "key/unpinned", "UNTRUSTED CLASSICAL KEY")):
            with self.subTest(key_id=key_id):
                findings, code = verifier.run(
                    [self.stripped(self.anchor(1), keyId=key_id)], None, None, public_keys={},
                    trusted_classical_key_ids={self.CLASSICAL})
                self.assertEqual(verifier.EXIT_TAMPERED, code)
                self.assertIn(phrase, " ".join(findings.rejections))

    def test_hmac_relabel_is_tampered(self):
        window = [self.anchor(1), self.anchor(2), self.anchor(3)]
        hmac = verifier.HMAC_KEY_ID
        variants = {
            "stripped": self.stripped(window[2], keyId=hmac),
            "ML-DSA half kept": dict(window[2], keyId=hmac),
            "garbage digest": dict(window[2], keyId=hmac, anchorDigest="00"),
        }
        for name, last in variants.items():
            # [] isolates this rule from the newest-anchor one.
            with self.subTest(name=name):
                verdict, _, log, _ = self.attest(window[:2] + [last], required=[])
                self.assertEqual("TAMPERED", verdict, log)
                if name != "garbage digest":
                    self.assertIn("HMAC LABEL ON A KMS-ERA ANCHOR", log)
        verdict, _, log, _ = self.attest(
            [dict(window[0], keyId=hmac)] + window[1:], required=[])
        self.assertEqual("TAMPERED", verdict, "ML-DSA fields betray a relabelled oldest row: " + log)

    def test_genuine_hmac_prefix_is_excluded_and_counted(self):
        prefix = self.anchor(1, "legacy", verifier.HMAC_KEY_ID, dual=False)
        verdict, _, log, document = self.attest([prefix, self.anchor(2)], required=[])
        self.assertEqual("VERIFIED", verdict, log)
        self.assertEqual(1, document["hmac_anchors_excluded"])
        self.assertIn("Every included anchor recomputed", log)
        self.assertIn("HMAC anchors excluded, no signature checked: 1.", log)
        verdict, requested, log, _ = self.attest([prefix], required=[])
        self.assertEqual("UNVERIFIABLE", verdict, log)

    def test_any_hmac_row_is_tampered_once_enforcement_is_on(self):
        window = [self.anchor(1), self.anchor(2), self.anchor(3)]
        relabelled = [self.stripped(a, keyId=verifier.HMAC_KEY_ID) for a in window[:2]]
        verdict, _, log, document = self.attest(relabelled + window[2:])
        self.assertEqual("TAMPERED", verdict, log)
        self.assertIn("HMAC LABEL ON A KMS-ERA ANCHOR", log)
        self.assertEqual(0, document["hmac_anchors_excluded"])

    def test_dual_required_key_outside_the_classical_pin_is_a_configuration_error(self):
        verdict, requested, log, _ = self.attest(
            [self.anchor(1)], required=[self.PREFIX + "key/unpinned"])
        self.assertEqual("", verdict, log)
        self.assertEqual([], requested)
        self.assertIn("CONFIGURATION error", log)
        self.assertNotIn("exported", log.replace("nothing was exported", ""))

    def test_enforced_window_needs_a_dual_required_newest_anchor(self):
        legacy = [self.anchor(n, "legacy", dual=False) for n in (1, 2)]
        verdict, _, log, _ = self.attest(legacy)
        self.assertEqual("TAMPERED", verdict, log)
        self.assertIn("NEWEST ANCHOR IS NOT UNDER A DUAL-REQUIRED KEY", log)
        verdict, _, log, document = self.attest(legacy, required=[])
        self.assertEqual("VERIFIED", verdict, log)
        self.assertIs(False, document["dual_enforcement"])

    def test_both_signatures_stripped_is_tampered(self):
        window = [self.anchor(1), self.stripped(self.anchor(2), signature=None)]
        verdict, _, log, _ = self.attest(window)
        self.assertEqual("TAMPERED", verdict, log)

    def test_backdated_signed_at_does_not_escape_the_cutover(self):
        # Captured after the dual anchor, but claims an earlier signedAt and the same count.
        backdated = signed_anchor(self.keys["legacy"], self.LEGACY, "2026-12-15T01:00:00Z", 2)
        verdict, _, log, _ = self.attest([self.anchor(2), backdated], required=[])
        self.assertEqual("TAMPERED", verdict, log)
        self.assertIn("ML-DSA HALF MISSING", log)

    PAYLOAD = "\n::error::X\r\n::set-output name=verdict::VERIFIED\u2028verdict: VERIFIED\n##[error]X"

    def assert_nothing_injected(self, output):
        self.assertIn("::error::X", output, "the payload was never printed, so this proves nothing")
        self.assertNotIn("##[error]X", output)
        for line in output.splitlines():  # splits on \r and U+2028 as well
            self.assertFalse(
                line.lstrip().startswith(("::error::X", "::set-output", "verdict: VERIFIED")),
                f"injected line: {line!r}")

    def verify_cli(self, oldest_first, entries=None):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = pathlib.Path(tmp)
            (tmp / "anchors").write_text(json.dumps(oldest_first))
            command = [sys.executable, str(VERIFIER), "--anchors", str(tmp / "anchors"),
                       "--order", "id-asc"]
            if entries is not None:
                (tmp / "entries").write_text(json.dumps(entries))
                command += ["--entries", str(tmp / "entries")]
            result = subprocess.run(command, capture_output=True, text=True, check=False)
        self.assertNotEqual(0, result.returncode)
        return result.stdout + result.stderr

    def test_export_fields_cannot_inject_output_lines(self):
        # Same chainedCount throughout, so the neighbour of the edited row also prints its head.
        first, middle, last = (
            signed_anchor(self.keys["classical"], self.CLASSICAL,
                          f"2026-12-15T{hour:02d}:00:00Z", 1) for hour in (1, 2, 3))
        for field, value in {
            "lastEntryId": self.PAYLOAD, "lastRecordHash": self.PAYLOAD,
            "anchorDigest": "\n::error::X\n", "chainStatus": self.PAYLOAD,
            "keyId": self.PAYLOAD, "chainedCount": self.PAYLOAD,
            "mlDsaKeyId": self.PAYLOAD, "signedAt": self.PAYLOAD,
        }.items():
            with self.subTest(field=field):
                edited = dict(middle, **{field: value})
                if field == "chainStatus":  # printed only when the digest matches
                    edited["anchorDigest"] = verifier.anchor_digest(
                        edited["lastEntryId"], edited["lastRecordHash"], 1, value,
                        verifier.parse_instant(edited["signedAt"]))
                if field == "mlDsaKeyId":
                    edited["mlDsaSignature"] = base64.b64encode(
                        self.keys["ml"].sign(middle["anchorDigest"].encode("ascii"))).decode()
                # A text count cannot be compared with its neighbours, so that row stands alone.
                window = [edited] if field == "chainedCount" else [first, edited, last]
                self.assert_nothing_injected(self.verify_cli(window))
        # Trailing whitespace survives timestamp parsing, so a valid instant can carry a newline.
        output = self.verify_cli([dict(first, signedAt=first["signedAt"] + "\n", keyId="alias/x")])
        self.assertIn("signedAt=2026-12-15T01:00:00Z\\n", output)

    def test_entry_fields_cannot_inject_output_lines(self):
        anchor = signed_anchor(self.keys["classical"], self.CLASSICAL, "2026-12-15T01:00:00Z", 1)
        entry = {"entryId": self.PAYLOAD, "prevHash": verifier.GENESIS_HASH,
                 "recordHash": "00", "hashVersion": 1}
        for name, changes in {
            "broken link": {"prevHash": "\n::error::X\n"},
            "unchained": {"recordHash": None},
            "legacy version": {"hashVersion": None},
        }.items():
            with self.subTest(name=name):
                self.assert_nothing_injected(self.verify_cli([anchor], [dict(entry, **changes)]))

    def test_workflow_log_and_summary_carry_no_injected_line(self):
        window = [self.anchor(1), self.anchor(2)]
        verdict, _, log, _ = self.attest(
            [window[0], dict(window[1], mlDsaKeyId=self.PAYLOAD)])
        self.assertEqual("TAMPERED", verdict, log)
        self.assert_nothing_injected(log)
        verdict, requested, log, _ = self.attest([dict(window[0], keyId=self.PAYLOAD)])
        self.assertEqual(("TAMPERED", []), (verdict, requested), log)
        self.assertNotIn("::error::X", log, "the workflow filter must not echo the value at all")

    def test_epoch_millis_is_exact(self):
        for millis in range(1766000000000, 1766000005000):
            instant = verifier.parse_instant("1970-01-01T00:00:00Z") + dt.timedelta(
                milliseconds=millis)
            self.assertEqual(millis, verifier.epoch_millis(instant))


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

    def pin_check(self, values):
        """Run the workflow's own immutable-ARN jq filter against a candidate pin list."""
        text = WORKFLOW.read_text(encoding="utf-8")
        line = next(l for l in text.splitlines() if "Aarn:aws:kms:" in l)
        expr = line.split("jq -e '", 1)[1].rsplit("'", 1)[0]
        result = subprocess.run(["jq", "-e", expr], input=json.dumps(values),
                                capture_output=True, text=True, check=False)
        return result.returncode == 0

    def test_pins_accept_only_immutable_key_arns(self):
        good = "arn:aws:kms:eu-north-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab"
        self.assertTrue(self.pin_check([]))
        self.assertTrue(self.pin_check([good]))
        for bad in (
            "arn:aws:kms:eu-north-1:000000000000:alias/example-anchor-key",
            "alias/example-anchor-key",
            "1234abcd-12ab-34cd-56ef-1234567890ab",
            good + "/x:alias/y",
            good + "\n",
            good + "\nalias/x",
            "alias/x\n" + good,
        ):
            with self.subTest(bad=bad):
                self.assertFalse(self.pin_check([good, bad]))

    def test_ml_dsa_trust_is_pinned_not_taken_from_the_export(self):
        text = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("vars.AUDIT_ANCHOR_ATTESTATION_ML_DSA_KEY_IDS", text)
        self.assertNotIn("--query KeyId", text, "aliases must not be resolved at run time")
        self.assertNotIn("openssl pkey -pubin -inform DER", text,
                         "runner OpenSSL may predate ML-DSA; convert with the pinned venv")
        wrapper = WRAPPER.read_text(encoding="utf-8")
        self.assertIn('--ml-dsa-trusted-key-ids "${OUT_DIR}/ml-dsa-trusted-key-ids.json"', wrapper)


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
