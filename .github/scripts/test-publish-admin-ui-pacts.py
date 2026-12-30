#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise provenance and publication failures without contacting a broker."""
import copy
import io
import tarfile
import shutil
import base64
import fnmatch
import re
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch, MagicMock
import urllib.error

import yaml

spec = importlib.util.spec_from_file_location("publisher", Path(__file__).with_name("publish-admin-ui-pacts.py"))
publisher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publisher)


class PublicationTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        (self.root / "pacts").mkdir()
        for provider in ["openbank-billing-service", "openbank-product-catalog",
                         "openbank-flaky-test-hunter", "openbank-case-coordinator-agent",
                         "openbank-context-service"]:
            p = self.root / "pacts" / f"openbank-admin-ui-{provider}.json"
            p.write_text(json.dumps({"consumer": {"name": "openbank-admin-ui"},
                                     "provider": {"name": provider},
                                     "interactions": [{"description": provider}]}))
        # The verified JVM receipt may be run-scoped, while this publisher bundles only Admin UI.
        (self.root / "pacts" / "openbank-ledger-openbank-payment-service.json").write_text(
            json.dumps({"consumer": {"name": "openbank-ledger"},
                        "provider": {"name": "openbank-payment-service"},
                        "interactions": [{"description": "ledger payment"}]})
        )
        def git(*args):
            return subprocess.check_output(["git", *args], cwd=self.root, stderr=subprocess.DEVNULL)
        git("init")
        git("add", *[str(path.relative_to(self.root)) for path in (self.root / "pacts").glob("*.json")])
        git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.test",
            "-c", "commit.gpgsign=false", "commit", "-m", "fixture")
        self.sha = git("rev-parse", "HEAD").decode().strip()
        self.marker = self.root / "marker"
        self.marker.touch()
        os.utime(self.marker, ns=(1, 1))
        self.jvm_manifest = self.root / "verified-jvm-pacts.txt"
        self.jvm_manifest.write_text("")
        self.bundle = publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.env = {"GITHUB_EVENT_NAME": "push", "GITHUB_REF": "refs/heads/main",
                    "PACT_BROKER_URL": "https://broker.example", "PACT_BROKER_USERNAME": "fixture",
                    "PACT_BROKER_PASSWORD": "test-only"}

    def body(self, bundle=None):
        return publisher.payload(self.root, self.sha, self.bundle if bundle is None else bundle,
                                 "https://example.test/build")

    def run_prepare_cli(self, sha, bundle, marker=None, jvm_manifest=None):
        env = dict(os.environ, GITHUB_SHA=sha)
        return subprocess.run(
            [sys.executable, str(Path(__file__).with_name("publish-admin-ui-pacts.py")),
             "prepare", "--root", str(self.root), "--marker", str(marker or self.marker),
             "--jvm-pacts-manifest", str(jvm_manifest or self.jvm_manifest),
             "--bundle", str(bundle)],
            cwd=self.root, env=env, text=True,
            capture_output=True, check=False,
        )

    def workflow_main_fixture(self):
        workflow = yaml.safe_load(Path(__file__).parents[1].joinpath("workflows/pact-drift-check.yml").read_text())
        script_dir = self.root / ".github/scripts"
        script_dir.mkdir(parents=True)
        shutil.copyfile(Path(__file__).with_name("classify-pact-drift-scope.py"),
                        script_dir / "classify-pact-drift-scope.py")
        subprocess.run(["git", "add", ".github/scripts/classify-pact-drift-scope.py"],
                       cwd=self.root, check=True)
        subprocess.run(["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test",
                        "-c", "commit.gpgsign=false", "commit", "-qm", "trusted classifier fixture"],
                       cwd=self.root, check=True)
        base = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=self.root, text=True).strip()
        ui = self.root / "openbank-admin-ui/src/page.tsx"
        ui.parent.mkdir(parents=True)
        ui.write_text("synthetic UI-only change")
        subprocess.run(["git", "add", "openbank-admin-ui/src/page.tsx"], cwd=self.root, check=True)
        subprocess.run(["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test",
                        "-c", "commit.gpgsign=false", "commit", "-qm", "UI fixture"], cwd=self.root, check=True)
        self.sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=self.root, text=True).strip()
        runner = self.root / "runner"
        runner.mkdir()
        self.marker = runner / "pact-regen-marker"
        self.marker.touch()
        os.utime(self.marker, (100, 100))
        all_pacts = sorted(self.root.joinpath("pacts").glob("*.json"))
        jvm = [p for p in all_pacts if "case-coordinator-agent" in p.name or p.name.startswith("openbank-ledger-")]
        selected = [p for p in jvm if p.name.startswith("openbank-admin-ui-")]
        for pact in all_pacts:
            os.utime(pact, (1 if pact in jvm else 200, 1 if pact in jvm else 200))
        for name, paths in [("expected-jvm-pacts.txt", selected), ("all-jvm-pacts.txt", jvm)]:
            (runner / name).write_text("".join(f"{p.relative_to(self.root)}\n" for p in paths))
        (runner / "pact-uncovered.txt").write_text("")
        (runner / "jvm-pacts").mkdir()
        for shard in ["ui", "0", "1", "2", "3"]:
            with tarfile.open(runner / f"jvm-pacts/jvm-pacts-{shard}.tar", "w") as archive:
                if shard in ["ui", "0"]:
                    for pact in selected if shard == "ui" else jvm:
                        data = pact.read_bytes()
                        info = tarfile.TarInfo(str(pact.relative_to(self.root)))
                        info.size, info.mtime = len(data), 1
                        archive.addfile(info, io.BytesIO(data))
        return workflow, base, runner

    def workflow_scope(self, workflow, base, runner, event):
        step = next(s for s in workflow["jobs"]["pact-scope"]["steps"] if s.get("id") == "scope")
        self.assertEqual(step["env"]["EVENT_NAME"], "${{ github.event_name }}")
        self.assertEqual(step["env"]["PR_BASE_SHA"], "${{ github.event.pull_request.base.sha }}")
        self.assertEqual(step["env"]["PUSH_BASE_SHA"], "${{ github.event.before }}")
        output = runner / "scope-output"
        output.unlink(missing_ok=True)
        result = subprocess.run(["bash", "-c", step["run"]], cwd=self.root, capture_output=True,
                                env=dict(os.environ, PR_BASE_SHA=base, PUSH_BASE_SHA=base,
                                         HEAD_SHA=self.sha, RUNNER_TEMP=str(runner),
                                         GITHUB_WORKSPACE=str(self.root), GITHUB_OUTPUT=str(output), EVENT_NAME=event),
                                text=True, check=False)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        outputs = dict(line.split("=", 1) for line in output.read_text().splitlines())
        self.assertEqual(json.loads(outputs["shards"]),
                         ["ui"] if outputs["mode"] == "ui-only" else ["0", "1", "2", "3"])
        return outputs["mode"]

    def workflow_pact_step(self, workflow, runner, mode, name):
        step = next(s for s in workflow["jobs"]["drift-check"]["steps"] if s.get("name") == name)
        return subprocess.run(["bash", "-c", step["run"]], cwd=self.root, capture_output=True, text=True,
                              env=dict(os.environ, RUNNER_TEMP=str(runner), SCOPE_MODE=mode,
                                       SCOPE_RESULT="success"), check=False)

    def rewrite_js_pacts(self, runner):
        jvm = set((runner / "all-jvm-pacts.txt").read_text().splitlines())
        stamp = self.marker.stat().st_mtime_ns + 1_000_000_000
        for pact in self.root.joinpath("pacts").glob("*.json"):
            if str(pact.relative_to(self.root)) not in jvm:
                os.utime(pact, ns=(stamp, stamp))

    def test_ui_only_main_requires_selected_archive_proof_before_complete_publication(self):
        workflow, base, runner = self.workflow_main_fixture()
        required = self.workflow_scope(workflow, base, runner, "push")
        self.assertEqual(required, "ui-only")
        archive = runner / "jvm-pacts/jvm-pacts-ui.tar"
        saved = archive.read_bytes()
        archive.unlink()
        missing = self.workflow_pact_step(workflow, runner, required,
                                         "Verify shard coverage and restore regenerated JVM contracts")
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn("Missing regenerated JVM Pact archive", missing.stdout)
        self.assertFalse((runner / "verified-jvm-pacts.txt").exists())
        archive.write_bytes(saved)
        restored = self.workflow_pact_step(workflow, runner, required,
                                          "Verify shard coverage and restore regenerated JVM contracts")
        self.assertEqual(restored.returncode, 0, restored.stdout + restored.stderr)
        case_pact = self.root / "pacts/openbank-admin-ui-openbank-case-coordinator-agent.json"
        self.assertLessEqual(case_pact.stat().st_mtime_ns, self.marker.stat().st_mtime_ns)
        self.rewrite_js_pacts(runner)
        fresh = self.workflow_pact_step(workflow, runner, required,
                                       "Verify every committed pact was actually regenerated")
        self.assertEqual(fresh.returncode, 0, fresh.stdout + fresh.stderr)
        bundle = publisher.prepare(self.root, self.sha, self.marker, runner / "verified-jvm-pacts.txt")
        self.assertEqual(len(bundle["files"]), 5)
        self.assertTrue(any("case-coordinator-agent" in name for name in bundle["files"]))

    def test_ui_only_pr_requires_selected_jvm_proof_and_cannot_publish(self):
        workflow, base, runner = self.workflow_main_fixture()
        required = self.workflow_scope(workflow, base, runner, "pull_request")
        self.assertEqual(required, "ui-only")
        restored = self.workflow_pact_step(workflow, runner, required,
                                          "Verify shard coverage and restore regenerated JVM contracts")
        self.assertEqual(restored.returncode, 0, restored.stdout + restored.stderr)
        stale = self.workflow_pact_step(workflow, runner, required,
                                       "Verify every committed pact was actually regenerated")
        self.assertNotEqual(stale.returncode, 0)
        self.assertFalse((runner / "verified-jvm-pacts.txt").exists())
        self.rewrite_js_pacts(runner)
        fresh = self.workflow_pact_step(workflow, runner, required,
                                       "Verify every committed pact was actually regenerated")
        self.assertEqual(fresh.returncode, 0, fresh.stdout + fresh.stderr)
        receipt = runner / "verified-jvm-pacts.txt"
        self.assertEqual(receipt.read_text(),
                         "pacts/openbank-admin-ui-openbank-case-coordinator-agent.json\n")
        bundle = publisher.prepare(self.root, self.sha, self.marker, receipt)
        self.assertEqual(len(bundle["files"]), 5)
        receipt.write_text("")
        with self.assertRaises(publisher.PublicationFailure) as failure:
            publisher.prepare(self.root, self.sha, self.marker, runner / "verified-jvm-pacts.txt")
        self.assertEqual(failure.exception.stage, "freshness")
        with patch.object(publisher.urllib.request, "build_opener") as opener:
            with self.assertRaises(publisher.PublicationFailure) as failure:
                publisher.publish({}, dict(self.env, GITHUB_EVENT_NAME="pull_request"))
            self.assertEqual(failure.exception.stage, "trusted-main")
            opener.assert_not_called()

    def test_missing_base_classifier_requires_all_four_archives(self):
        workflow, _, runner = self.workflow_main_fixture()
        mode = self.workflow_scope(workflow, "0" * 40, runner, "push")
        self.assertEqual(mode, "full")
        shutil.copyfile(runner / "all-jvm-pacts.txt", runner / "expected-jvm-pacts.txt")
        archive = runner / "jvm-pacts/jvm-pacts-3.tar"
        saved = archive.read_bytes()
        archive.unlink()
        missing = self.workflow_pact_step(workflow, runner, mode,
                                         "Verify shard coverage and restore regenerated JVM contracts")
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn("Missing regenerated JVM Pact archive", missing.stdout)
        archive.write_bytes(saved)
        restored = self.workflow_pact_step(workflow, runner, mode,
                                          "Verify shard coverage and restore regenerated JVM contracts")
        self.assertEqual(restored.returncode, 0, restored.stdout + restored.stderr)
        self.rewrite_js_pacts(runner)
        fresh = self.workflow_pact_step(workflow, runner, mode,
                                       "Verify every committed pact was actually regenerated")
        self.assertEqual(fresh.returncode, 0, fresh.stdout + fresh.stderr)
        self.assertEqual((runner / "verified-jvm-pacts.txt").read_text(),
                         (runner / "all-jvm-pacts.txt").read_text())

    def test_prepare_cli_classifies_bad_revision_without_local_details(self):
        result = self.run_prepare_cli("0" * 40, self.root / "bundle.json")
        self.assertEqual(result.returncode, 1)
        self.assertIn("Pact publication failed at source-validation", result.stderr)
        self.assertNotIn(str(self.root), result.stderr)

    def test_prepare_cli_classifies_modified_source_without_local_details(self):
        pact = next((self.root / "pacts").glob("openbank-admin-ui-*.json"))
        pact.write_text(pact.read_text() + " ")
        result = self.run_prepare_cli(self.sha, self.root / "bundle.json")
        self.assertEqual(result.returncode, 1)
        self.assertIn("Pact publication failed at source-validation", result.stderr)
        self.assertNotIn(str(self.root), result.stderr)

    def test_prepare_cli_rejects_missing_freshness_proof(self):
        result = self.run_prepare_cli(self.sha, self.root / "bundle.json",
                                      jvm_manifest=self.root / "missing-manifest")
        self.assertEqual(result.returncode, 1)
        self.assertIn("Pact publication failed at freshness-proof", result.stderr)
        self.assertNotIn(str(self.root), result.stderr)

    def test_prepare_cli_classifies_missing_marker_without_local_details(self):
        result = self.run_prepare_cli(self.sha, self.root / "bundle.json",
                                      marker=self.root / "missing-marker")
        self.assertEqual(result.returncode, 1)
        self.assertIn("Pact publication failed at marker-read", result.stderr)
        self.assertNotIn(str(self.root), result.stderr)

    def test_prepare_cli_classifies_bundle_write_failure_without_local_details(self):
        result = self.run_prepare_cli(self.sha, self.root)
        self.assertEqual(result.returncode, 1)
        self.assertIn("Pact publication failed at bundle-write", result.stderr)
        self.assertNotIn(str(self.root), result.stderr)

    def test_prepare_accepts_archive_verified_jvm_contract_with_older_runner_clock(self):
        pact = self.root / "pacts" / "openbank-ledger-openbank-payment-service.json"
        os.utime(pact, ns=(1, 1))
        self.jvm_manifest.write_text(f"{pact.relative_to(self.root)}\n")
        bundle = publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertNotIn(str(pact.relative_to(self.root)), bundle["files"])

    def test_prepare_accepts_selected_jvm_manifest_and_bundles_only_admin_ui(self):
        pacts = sorted((self.root / "pacts").glob("*.json"))
        jvm_paths = [pacts[0].relative_to(self.root), pacts[-1].relative_to(self.root)]
        for pact in pacts:
            os.utime(pact, ns=(1, 1))
        for pact in pacts[1:-1]:
            os.utime(pact, None)
        self.jvm_manifest.write_text("".join(f"{path}\n" for path in sorted(jvm_paths)))
        bundle = publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertEqual(len(bundle["files"]), 5)
        self.assertNotIn(str(jvm_paths[-1]), bundle["files"])

    def test_prepare_rejects_stale_pactjs_and_uncovered_jvm_contracts(self):
        pacts = sorted((self.root / "pacts").glob("*.json"))
        os.utime(pacts[0], ns=(1, 1))
        os.utime(pacts[1], ns=(1, 1))
        self.jvm_manifest.write_text("")
        with self.assertRaises(publisher.PublicationFailure) as js_failure:
            publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertEqual(js_failure.exception.stage, "freshness")

        os.utime(pacts[1], None)
        self.jvm_manifest.write_text(f"{pacts[0].relative_to(self.root)}\n")
        bundle = publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertIn(str(pacts[0].relative_to(self.root)), bundle["files"])

    def test_prepare_rejects_duplicate_or_out_of_scope_jvm_manifest(self):
        pact = next((self.root / "pacts").glob("*.json"))
        relative = pact.relative_to(self.root)
        self.jvm_manifest.write_text(f"{relative}\n{relative}\n")
        with self.assertRaises(publisher.PublicationFailure) as duplicate:
            publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertEqual(duplicate.exception.stage, "freshness-proof")
        self.jvm_manifest.write_text("pacts/not-tracked.json\n")
        with self.assertRaises(publisher.PublicationFailure) as out_of_scope:
            publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertEqual(out_of_scope.exception.stage, "freshness-proof")

    def test_prepare_rejects_symlink_manifest(self):
        target = self.root / "manifest-target"
        target.write_text("")
        link = self.root / "manifest-link"
        link.symlink_to(target)
        with self.assertRaises(publisher.PublicationFailure) as failure:
            publisher.prepare(self.root, self.sha, self.marker, link)
        self.assertEqual(failure.exception.stage, "freshness-proof")

    def test_prepare_rejects_invalid_utf8_manifest(self):
        self.jvm_manifest.write_bytes(b"\xff\xfe")
        with self.assertRaises(publisher.PublicationFailure) as failure:
            publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertEqual(failure.exception.stage, "freshness-proof")

    def test_prepare_rejects_noncanonical_path_in_manifest(self):
        pact = next((self.root / "pacts").glob("*.json"))
        self.jvm_manifest.write_text(f"../{pact.relative_to(self.root)}\n")
        with self.assertRaises(publisher.PublicationFailure) as failure:
            publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertEqual(failure.exception.stage, "freshness-proof")

    def test_real_consumer_and_generator_inputs_trigger_both_lanes(self):
        workflow = Path(__file__).parents[1] / "workflows" / "pact-drift-check.yml"
        text = workflow.read_text()
        for event in ["pull_request", "push"]:
            block = re.search(rf"(?ms)^  {event}:\n(.*?)(?=^  [a-z_]+:|^permissions:)", text)
            self.assertIsNotNone(block)
            patterns = re.findall(r'^      - "([^"\n]+)"$', block.group(1), re.M)
            for path in ["openbank-admin-ui/src/lib/services/bff.ts",
                         "openbank-admin-ui/vitest.config.ts",
                         "openbank-admin-ui/src/app/api/approvals/pending/route.ts",
                         "openbank-case-coordinator-agent/build.gradle.kts",
                         "openbank-flaky-test-hunter/src/test/kotlin/contract/FlakyTestTriggerPactConsumerTest.kt",
                         "openbank-product-catalog/src/main/kotlin/domain/Product.kt",
                         "openbank-libs-testing/src/main/kotlin/TestSupport.kt",
                         "build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts",
                         "gradle/libs.versions.toml", "gradle.properties", "settings.gradle.kts",
                         ".github/scripts/await-admin-ui-pact-publication.py",
                         ".github/scripts/test-await-admin-ui-pact-publication.py",
                         ".github/workflows/verify-provider.yml"]:
                with self.subTest(event=event, path=path):
                    self.assertTrue(any(fnmatch.fnmatchcase(path, pattern) for pattern in patterns))

    def test_complete_set_and_revision(self):
        body = self.body()
        self.assertEqual(len(body["contracts"]), 5)
        self.assertEqual(body["pacticipantVersionNumber"], self.sha)
        self.assertEqual(body["branch"], "main")
        self.assertEqual({x["providerName"] for x in body["contracts"]},
                         {"openbank-billing-service", "openbank-product-catalog",
                          "openbank-flaky-test-hunter", "openbank-case-coordinator-agent",
                          "openbank-context-service"})

    def test_revision_mismatch(self):
        with self.assertRaises(ValueError):
            publisher.prepare(self.root, "0" * 40, self.marker, self.jvm_manifest)
        bad = copy.deepcopy(self.bundle); bad["sourceSha"] = "0" * 40
        with self.assertRaises(ValueError): self.body(bad)

    def test_missing_and_extra_contracts(self):
        for extra in [False, True]:
            bad = copy.deepcopy(self.bundle)
            if extra: bad["files"]["pacts/extra.json"] = {}
            else: bad["files"].pop(next(iter(bad["files"])))
            with self.assertRaises(ValueError): self.body(bad)

    def test_corrupt_content_and_digest(self):
        for field in ["sha256", "content"]:
            bad = copy.deepcopy(self.bundle)
            bad["files"][next(iter(bad["files"]))][field] = "corrupt"
            with self.assertRaises(ValueError): self.body(bad)

    def test_dirty_and_symlink_contracts(self):
        p = self.root / next(iter(self.bundle["files"]))
        p.write_text(p.read_text() + " ")
        with self.assertRaises(ValueError): self.body()
        p.unlink(); p.symlink_to(self.root / "not-a-contract")
        with self.assertRaises(ValueError): self.body()

    def test_archive_restored_jvm_contracts_are_proved_by_the_archive_not_mtime(self):
        # The drift job restores JVM-generated admin-ui pacts with `tar -x`, which keeps their
        # generation-time mtime — older than the marker. Main was red on exactly this (#10076).
        jvm = {"pacts/openbank-admin-ui-openbank-product-catalog.json",
               "pacts/openbank-admin-ui-openbank-flaky-test-hunter.json",
               "pacts/openbank-admin-ui-openbank-case-coordinator-agent.json"}
        os.utime(self.marker, ns=(10, 10))
        for name in self.bundle["files"]:
            if name not in jvm:
                os.utime(self.root / name, ns=(20, 20))  # PactJS: rewritten after the marker
        for name in jvm:
            os.utime(self.root / name, ns=(1, 1))  # restored with the archive's old mtime
        self.jvm_manifest.write_text("")
        with self.assertRaises(publisher.PublicationFailure):
            publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.jvm_manifest.write_text("".join(f"{name}\n" for name in sorted(jvm)))
        bundle = publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertEqual(set(bundle["files"]), set(self.bundle["files"]))
        # The exemption is per file: a PactJS contract that was NOT rewritten still fails.
        os.utime(self.root / "pacts/openbank-admin-ui-openbank-billing-service.json", ns=(1, 1))
        with self.assertRaises(publisher.PublicationFailure) as stale:
            publisher.prepare(self.root, self.sha, self.marker, self.jvm_manifest)
        self.assertEqual(stale.exception.stage, "freshness")

    def test_untrusted_events_never_contact_broker(self):
        for event, ref in [("pull_request", "refs/heads/main"), ("push", "refs/heads/topic"),
                           ("workflow_run", "refs/heads/main")]:
            with self.subTest(event=event), patch.object(publisher.urllib.request, "build_opener") as op:
                with self.assertRaises(publisher.PublicationFailure) as failure:
                    publisher.publish(self.body(), dict(self.env, GITHUB_EVENT_NAME=event, GITHUB_REF=ref))
                self.assertEqual(failure.exception.stage, "trusted-main")
                op.assert_not_called()

    def test_missing_config_never_contacts_broker(self):
        for key in ["PACT_BROKER_URL", "PACT_BROKER_USERNAME", "PACT_BROKER_PASSWORD"]:
            with patch.object(publisher.urllib.request, "build_opener") as op:
                with self.assertRaises(ValueError): publisher.publish(self.body(), dict(self.env, **{key: ""}))
                op.assert_not_called()
        with self.assertRaises(ValueError):
            publisher.publish(self.body(), dict(self.env, PACT_BROKER_URL="http://broker.example"))

    def test_acceptance_and_rejection(self):
        for status in [302, 401, 500]:
            opener = MagicMock()
            opener.open.return_value.__enter__.return_value.status = status
            with patch.object(publisher.urllib.request, "build_opener", return_value=opener):
                with self.assertRaises(ValueError): publisher.publish(self.body(), self.env)
            request = opener.open.call_args.args[0]
            self.assertEqual(request.method, "POST")
            self.assertEqual(request.full_url, "https://broker.example/contracts/publish")
            self.assertEqual(json.loads(request.data)["pacticipantVersionNumber"], self.sha)

    def test_readback_precedes_provider_dispatch_and_matches_exact_version(self):
        body = self.body()
        requests = []
        class Response:
            status = 200
            def __init__(self, data): self.data = data
            def __enter__(self): return self
            def __exit__(self, *_): return False
            def read(self, *_): return self.data
        def open_request(request, timeout):
            requests.append(request)
            if request.method == "POST": return Response(b"{}")
            contract = next(x for x in body["contracts"] if
                            f"/{x['providerName']}/" in request.full_url)
            expected = json.loads(base64.b64decode(contract["content"]))
            expected["_links"] = {"self": {"href": "broker-added"}}
            expected["createdAt"] = "broker-added"
            expected["interactions"][0]["_id"] = "broker-added"
            return Response(json.dumps(expected).encode())
        opener = MagicMock()
        opener.open.side_effect = open_request
        with patch.object(publisher.urllib.request, "build_opener", return_value=opener):
            providers = publisher.publish(body, self.env)
        self.assertEqual(providers, sorted(x["providerName"] for x in body["contracts"]))
        self.assertEqual([r.method for r in requests], ["POST"] + ["GET"] * 5)
        self.assertTrue(all(f"/version/{self.sha}" in r.full_url for r in requests[1:]))

    def test_readback_strips_only_observed_broker_metadata(self):
        expected = {"consumer": {"name": "openbank-admin-ui"},
                    "interactions": [{"description": "bill", "response": {"status": 200}}]}
        received = copy.deepcopy(expected)
        received.update({"_links": {"self": {}}, "createdAt": "broker-added"})
        received["interactions"][0]["_id"] = "broker-added"
        self.assertEqual(publisher.contract_readback(received), expected)
        received = copy.deepcopy(expected)
        received["interactions"][0]["response"]["status"] = 500
        received["interactions"][0]["_id"] = "broker-added"
        self.assertNotEqual(publisher.contract_readback(received), expected)
        received = copy.deepcopy(expected)
        received["interactions"][0]["unexpected"] = "broker-added"
        self.assertNotEqual(publisher.contract_readback(received), expected)

    def test_readback_allows_only_stale_pact_js_generator_version(self):
        expected = {
            "interactions": [{"description": "bill", "response": {"status": 200}}],
            "metadata": {
                "pact-js": {"version": "17.1.5"},
                "pactRust": {"ffi": "0.5.7", "models": "1.3.15"},
                "pactSpecification": {"version": "3.0.0"},
            },
        }
        received = copy.deepcopy(expected)
        received["metadata"]["pact-js"]["version"] = "17.1.4"
        self.assertTrue(publisher.same_contract(expected, received))

        for change in (
            lambda pact: pact["metadata"].pop("pact-js"),
            lambda pact: pact["metadata"]["pact-js"].update(version="invalid"),
            lambda pact: pact["metadata"]["pact-js"].update(plugin="unexpected"),
            lambda pact: pact["metadata"]["pactRust"].update(ffi="0.5.6"),
            lambda pact: pact["metadata"]["pactSpecification"].update(version="4.0.0"),
            lambda pact: pact["metadata"].update(other={"version": "17.1.4"}),
            lambda pact: pact["interactions"][0]["response"].update(status=500),
        ):
            with self.subTest(change=change):
                changed = copy.deepcopy(received)
                change(changed)
                self.assertFalse(publisher.same_contract(expected, changed))

    def test_readback_allows_only_stale_pact_jvm_generator_version(self):
        expected = {
            "interactions": [{"description": "read", "response": {"status": 200}}],
            "metadata": {
                "pact-jvm": {"version": "4.7.7"},
                "pactSpecification": {"version": "3.0.0"},
            },
        }
        received = copy.deepcopy(expected)
        received["metadata"]["pact-jvm"]["version"] = "4.7.3"
        self.assertTrue(publisher.same_contract(expected, received))

        for change in (
            lambda pact: pact["metadata"].pop("pact-jvm"),
            lambda pact: pact["metadata"]["pact-jvm"].update(version="invalid"),
            lambda pact: pact["metadata"]["pact-jvm"].update(plugin="unexpected"),
            lambda pact: pact["metadata"]["pactSpecification"].update(version="4.0.0"),
            lambda pact: pact["metadata"].update(other={"version": "4.7.3"}),
            lambda pact: pact["interactions"][0]["response"].update(status=500),
        ):
            with self.subTest(change=change):
                changed = copy.deepcopy(received)
                change(changed)
                self.assertFalse(publisher.same_contract(expected, changed))

    def test_mismatched_readback_fails_closed(self):
        opener = MagicMock()
        opener.open.return_value.__enter__.return_value.status = 201
        opener.open.return_value.__enter__.return_value.read.return_value = b'{"interactions":[]}'
        with (patch.object(publisher.urllib.request, "build_opener", return_value=opener),
              self.assertRaises(publisher.PublicationFailure) as failure):
            publisher.publish(self.body(), self.env)
        self.assertEqual(failure.exception.stage, "readback-mismatch")
        self.assertRegex(failure.exception.provider, publisher.PROVIDER)
        self.assertEqual(failure.exception.details, "/consumer object/missing; "
                         "/interactions/0 object/missing; /provider object/missing")

    def test_readback_diagnostic_uses_only_bounded_schema_paths_and_types(self):
        secret = "do-not-log-token-or-url"
        expected = {"interactions": [{"request": {"headers": {"Authorization": secret},
                                                  "body": {"private-id": secret}},
                                      "response": {"status": 200}}],
                    "metadata": {secret: {"private-id": secret}}}
        received = copy.deepcopy(expected)
        received["interactions"][0]["request"]["headers"]["Authorization"] = "other-secret"
        received["interactions"][0]["request"]["body"]["private-id"] = "other-secret"
        received["interactions"][0]["response"]["status"] = 201
        received["metadata"][secret]["private-id"] = "other-secret"
        details = publisher.readback_difference_paths(expected, received)
        self.assertEqual(details, "/interactions/0/request/body object/object; "
                         "/interactions/0/request/headers object/object; "
                         "/interactions/0/response/status number/number; "
                         "/metadata/<field> object/object")
        self.assertNotIn(secret, details)
        many = {f"private-{i}": secret for i in range(20)}
        bounded = publisher.readback_difference_paths(many, {})
        self.assertLessEqual(len(bounded.split("; ")), 8)
        self.assertNotIn("private-", bounded)

    def test_malformed_broker_body_reports_only_safe_stage_and_provider(self):
        opener = MagicMock()
        opener.open.return_value.__enter__.return_value.status = 201
        opener.open.return_value.__enter__.return_value.read.return_value = b'not-json secret-token'
        with (patch.object(publisher.urllib.request, "build_opener", return_value=opener),
              self.assertRaises(publisher.PublicationFailure) as failure):
            publisher.publish(self.body(), self.env)
        self.assertEqual(failure.exception.stage, "readback-json")
        self.assertRegex(failure.exception.provider, publisher.PROVIDER)
        self.assertNotIn("secret-token", str(failure.exception))

    def test_provider_name_must_be_a_service_not_a_matrix_expression(self):
        path = self.root / next(iter(self.bundle["files"]))
        pact = json.loads(path.read_text())
        pact["provider"]["name"] = "${{ github.token }}"
        path.write_text(json.dumps(pact))
        with self.assertRaises(ValueError): publisher.source(self.root, self.sha)

    def test_network_failure_and_redirect_not_success(self):
        with patch.object(publisher.urllib.request, "build_opener") as op:
            op.return_value.open.side_effect = urllib.error.URLError("secret broker URL")
            with self.assertRaises(publisher.PublicationFailure) as failure:
                publisher.publish(self.body(), self.env)
        self.assertEqual(failure.exception.stage, "broker-write-network")
        self.assertNotIn("secret broker URL", str(failure.exception))
        self.assertIsNone(publisher.NoRedirect().redirect_request(None, None, 302, "redirect", {}, "https://other.example"))

    def test_http_failure_identifies_write_or_provider_readback(self):
        body = self.body()
        first_provider = body["contracts"][0]["providerName"]
        for fail_on_readback in (False, True):
            opener = MagicMock()
            response = MagicMock()
            response.__enter__.return_value.status = 200
            http_error = urllib.error.HTTPError("https://secret.example/path", 503,
                                               "private response", {}, None)
            opener.open.side_effect = [response, http_error] if fail_on_readback else http_error
            with (patch.object(publisher.urllib.request, "build_opener", return_value=opener),
                  self.assertRaises(publisher.PublicationFailure) as failure):
                publisher.publish(body, self.env)
            self.assertEqual(failure.exception.stage,
                             "broker-readback" if fail_on_readback else "broker-write")
            self.assertEqual(failure.exception.provider, first_provider if fail_on_readback else None)
            self.assertEqual(failure.exception.status, 503)
            self.assertNotIn("secret.example", str(failure.exception))
            http_error.close()


if __name__ == "__main__":
    unittest.main()
