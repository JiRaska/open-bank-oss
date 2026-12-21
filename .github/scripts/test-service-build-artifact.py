#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Synthetic artifact/provenance regressions; no network or cloud credentials."""
import copy
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

SOURCE = Path(__file__).with_name("service-build-artifact.py")
SPEC = importlib.util.spec_from_file_location("service_build_artifact", SOURCE)
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)
SHA = "a" * 40
REPO = "example/bank"
RUN = {"id": 123, "run_attempt": 2, "event": "push", "head_branch": "main", "head_sha": SHA,
       "path": MOD.WORKFLOW, "status": "completed", "conclusion": "success",
       "repository": {"full_name": REPO}, "head_repository": {"full_name": REPO}}


def archive(files):
    result = io.BytesIO()
    with zipfile.ZipFile(result, "w", zipfile.ZIP_DEFLATED) as zipped:
        for name, data in files.items():
            zipped.writestr(name, data)
    return result.getvalue()


class BuildArtifactTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.producer = self.root / "producer"
        self.build = self.producer / MOD.SERVICE / "build"
        (self.build / "quarkus-app/lib/main").mkdir(parents=True)
        (self.build / "quarkus-app/quarkus-run.jar").write_bytes(b"runner")
        with zipfile.ZipFile(self.build / "quarkus-app/lib/main/example.jar", "w") as jar:
            jar.writestr("com/openbank/libs/Example.class", b"library")
        (self.build / "reports").mkdir()
        library = self.build / "quarkus-app/lib/main/example.jar"
        digest = hashlib.sha256(library.read_bytes()).hexdigest()
        bom = {"bomFormat": "CycloneDX", "components": [{"group": "com.openbank", "name": "openbank-libs-runtime", "version": "0.1.0-SNAPSHOT", "purl": "pkg:maven/com.openbank/openbank-libs-runtime@0.1.0-SNAPSHOT?project_path=%3Aopenbank-libs-runtime", "hashes": [{"alg": "SHA-256", "content": digest}]}]}
        (self.build / "reports/bom.json").write_text(json.dumps(bom))
        receipt = MOD.VERIFIER.verify(bom, [{"projectPath": ":openbank-libs-runtime", "file": str(library)}], self.build / "quarkus-app")
        (self.build / MOD.RECEIPT).parent.mkdir(parents=True)
        (self.build / MOD.RECEIPT).write_text(json.dumps(receipt))
        self.out = self.root / "out"
        self.env = {"RUNNER_ARCH": "ARM64", "RUNNER_OS": "Linux", "ANALYTICS_SINK_TYPE": "clickhouse", "AGENT_SVID_NONCE_STORE": "redis"}
        with patch.dict(os.environ, self.env):
            MOD.pack(MOD.SERVICE, SHA, 123, 2, self.out, self.producer)
        self.bundle = (self.out / "deploy-build.zip").read_bytes()
        self.destination = self.root / "destination"
        (self.destination / MOD.SERVICE).mkdir(parents=True)
        self.outer = archive({"deploy-build.zip": self.bundle})
        self.item = {"id": 456, "expired": False, "size_in_bytes": len(self.outer),
                     "digest": "sha256:" + hashlib.sha256(self.outer).hexdigest(),
                     "name": MOD.artifact_name(SHA, 2),
                     "workflow_run": {"id": 123, "head_sha": SHA, "head_branch": "main"}}

    def validate(self, raw):
        return MOD.validate_bundle(raw, SHA, 123, 2)

    def modified_manifest(self, key, value):
        files = MOD.read_zip(self.bundle)
        manifest = json.loads(files["manifest.json"])
        manifest[key] = value
        files["manifest.json"] = json.dumps(manifest)
        return archive(files)

    def install_gh(self, *, run=None, item=None, bundle=None, fail=False):
        fixture = self.root / "fixture"
        fixture.mkdir(exist_ok=True)
        (fixture / "run.json").write_text(json.dumps(RUN if run is None else run))
        (fixture / "artifact.json").write_text(json.dumps(self.item if item is None else item))
        (fixture / "artifact.zip").write_bytes(self.outer if bundle is None else archive({"deploy-build.zip": bundle}))
        stub = self.root / "gh"
        stub.write_text("#!/usr/bin/env python3\nimport json, os, pathlib, sys\np=pathlib.Path(os.environ['FIXTURE'])\n"
                        + ("sys.exit(1)\n" if fail else "")
                        + "endpoint=sys.argv[2]\n"
                        + "if endpoint.endswith('/zip'): sys.stdout.buffer.write((p/'artifact.zip').read_bytes())\n"
                        + "elif '/artifacts?' in endpoint: print(json.dumps({'artifacts':[json.loads((p/'artifact.json').read_text())]}))\n"
                        + "elif '/attempts/' in endpoint: print((p/'run.json').read_text())\n"
                        + "else: print(json.dumps({'workflow_runs':[json.loads((p/'run.json').read_text())]}))\n")
        stub.chmod(0o755)
        return {"PATH": str(self.root) + os.pathsep + os.environ["PATH"], "FIXTURE": str(fixture)}

    def restore_cli(self, **kwargs):
        output = self.root / "output"
        with patch.dict(os.environ, self.install_gh(**kwargs) | {"GITHUB_OUTPUT": str(output)}):
            result = subprocess.run([os.sys.executable, str(SOURCE), "restore", "--repo", REPO,
                                     "--service", MOD.SERVICE, "--sha", SHA,
                                     "--destination", str(self.destination)], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        return output.read_text()

    def test_pack_restore_roundtrip_through_stub_gh(self):
        self.assertEqual(self.restore_cli(), "restored=true\n")
        self.assertEqual((self.destination / MOD.SERVICE / "build/quarkus-app/lib/main/example.jar").read_bytes(), (self.build / "quarkus-app/lib/main/example.jar").read_bytes())

    def test_restore_reports_verified_artifact_identity_for_evidence_only(self):
        evidence = {}
        with patch.dict(os.environ, self.install_gh()):
            self.assertTrue(MOD.restore(REPO, MOD.SERVICE, SHA, self.destination, evidence=evidence))
        self.assertEqual(evidence, {"sourceSha": SHA, "runId": 123, "attempt": 2,
                                    "artifactId": self.item["id"], "artifactDigest": self.item["digest"],
                                    "recipe": MOD.RECIPE, "platform": MOD.PLATFORM})

    def test_manifest_identity_recipe_architecture_and_inventory(self):
        for key, value in {"sha": "b" * 40, "service": "openbank-ledger-service", "runId": 124,
                           "attempt": 1, "platform": "linux/amd64", "recipe": "other", "schemaVersion": True,
                           "files": {}}.items():
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.validate(self.modified_manifest(key, value))

    def test_hash_and_unexpected_file(self):
        for name in ["quarkus-app/quarkus-run.jar", "unexpected"]:
            files = MOD.read_zip(self.bundle)
            files[name] = b"tampered"
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.validate(archive(files))

    def test_traversal_absolute_backslash_and_noncanonical_names(self):
        for name in ["../escape", "/escape", "quarkus-app/../escape", "quarkus-app\\escape", "./manifest.json", "quarkus-app//file"]:
            with self.subTest(name=name), self.assertRaises(ValueError):
                MOD.read_zip(archive({name: b"bad"}))

    def test_symlink_and_duplicate_entries(self):
        for symlink in [True, False]:
            buffer = io.BytesIO()
            with zipfile.ZipFile(buffer, "w") as zipped:
                info = zipfile.ZipInfo("file")
                info.external_attr = (stat.S_IFLNK | 0o777) << 16 if symlink else 0
                zipped.writestr(info, b"target")
                if not symlink:
                    import warnings
                    with warnings.catch_warnings():
                        warnings.simplefilter("ignore")
                        zipped.writestr("file", b"again")
            with self.subTest(symlink=symlink), self.assertRaises(ValueError):
                MOD.read_zip(buffer.getvalue())

    def test_limits_and_duplicate_manifest_keys(self):
        with patch.object(MOD, "MAX_BYTES", 1), self.assertRaises(ValueError):
            self.validate(self.bundle)
        with self.assertRaises(ValueError):
            MOD.json_object('{"sha":"one","sha":"two"}')

    def test_untrusted_runs_are_misses(self):
        for key, value in {"event": "pull_request", "head_branch": "feature", "head_sha": "b" * 40,
                           "path": ".github/workflows/other.yml", "conclusion": "failure", "status": "in_progress",
                           "head_repository": {"full_name": "fork/bank"}, "repository": {"full_name": "other/bank"}}.items():
            run = copy.deepcopy(RUN)
            run[key] = value
            self.assertFalse(MOD.trusted_run(run, REPO, SHA), key)
        self.assertEqual(self.restore_cli(run=run), "restored=false\n")
        self.assertFalse((self.destination / MOD.SERVICE / "build").exists())

    def test_bad_artifact_does_not_publish_partial_outputs(self):
        self.assertEqual(self.restore_cli(bundle=self.modified_manifest("platform", "linux/amd64")), "restored=false\n")
        self.assertEqual(list((self.destination / MOD.SERVICE).iterdir()), [])

    def test_expired_artifact_and_api_failure_are_misses(self):
        item = self.item | {"expired": True}
        self.assertEqual(self.restore_cli(item=item), "restored=false\n")
        (self.root / "output").unlink()
        self.assertEqual(self.restore_cli(fail=True), "restored=false\n")

    def test_artifact_provenance_and_corrupt_archive_are_misses(self):
        for item in [self.item | {"workflow_run": {"id": 124, "head_sha": SHA, "head_branch": "main"}},
                     self.item | {"name": MOD.artifact_name(SHA, 1)}]:
            self.assertEqual(self.restore_cli(item=item), "restored=false\n")
            (self.root / "output").unlink()
        self.assertEqual(self.restore_cli(bundle=b"not a ZIP"), "restored=false\n")
        self.assertEqual(list((self.destination / MOD.SERVICE).iterdir()), [])

    def test_missing_malformed_or_mismatched_outer_digest_are_misses(self):
        for digest in [None, "", "sha256:" + "g" * 64, "sha512:" + "a" * 64, "sha256:" + "0" * 64]:
            with self.subTest(digest=digest):
                self.assertEqual(self.restore_cli(item=self.item | {"digest": digest}), "restored=false\n")
                self.assertEqual(list((self.destination / MOD.SERVICE).iterdir()), [])
                (self.root / "output").unlink()

    def test_outer_size_mismatch_is_a_miss(self):
        self.assertEqual(self.restore_cli(item=self.item | {"size_in_bytes": len(self.outer) + 1}), "restored=false\n")
        self.assertEqual(list((self.destination / MOD.SERVICE).iterdir()), [])

    def test_self_consistent_inner_replacement_cannot_replace_api_bound_archive(self):
        files = MOD.read_zip(self.bundle)
        files["quarkus-app/quarkus-run.jar"] = b"replacement-runner"
        manifest = json.loads(files["manifest.json"])
        manifest["files"]["quarkus-app/quarkus-run.jar"] = {
            "size": len(files["quarkus-app/quarkus-run.jar"]),
            "sha256": hashlib.sha256(files["quarkus-app/quarkus-run.jar"]).hexdigest(),
        }
        files["manifest.json"] = json.dumps(manifest)
        altered = archive(files)
        self.validate(altered)  # Inner self-checks alone accept this replacement.
        self.assertEqual(self.restore_cli(bundle=altered), "restored=false\n")
        self.assertEqual(list((self.destination / MOD.SERVICE).iterdir()), [])

    def test_missing_receipt_and_stale_receipt_reject_self_consistent_bundle(self):
        for mode in ("missing", "stale"):
            files = MOD.read_zip(self.bundle)
            if mode == "missing":
                del files[MOD.RECEIPT]
            else:
                receipt = json.loads(files[MOD.RECEIPT])
                receipt["libraries"][0]["sha256"] = "0" * 64
                files[MOD.RECEIPT] = json.dumps(receipt).encode()
            manifest = json.loads(files.pop("manifest.json"))
            manifest["files"] = {name: {"size": len(data), "sha256": hashlib.sha256(data).hexdigest()} for name, data in files.items()}
            files["manifest.json"] = json.dumps(manifest)
            altered = archive(files)
            with self.assertRaises(ValueError):
                self.validate(altered)
            outer = archive({"deploy-build.zip": altered})
            item = self.item | {"size_in_bytes": len(outer), "digest": "sha256:" + hashlib.sha256(outer).hexdigest()}
            self.assertEqual(self.restore_cli(bundle=altered, item=item), "restored=false\n")
            self.assertEqual(list((self.destination / MOD.SERVICE).iterdir()), [])
            (self.root / "output").unlink()

    def test_empty_sbom_and_missing_runner_are_rejected(self):
        (self.build / "reports/bom.json").write_text('{"bomFormat":"CycloneDX","components":[]}')
        with patch.dict(os.environ, self.env), self.assertRaises(ValueError):
            MOD.pack(MOD.SERVICE, SHA, 123, 2, self.out, self.producer)
        files = MOD.read_zip(self.bundle)
        del files["quarkus-app/quarkus-run.jar"]
        with self.assertRaises(ValueError):
            self.validate(archive(files))

    def test_existing_build_preserved(self):
        target = self.destination / MOD.SERVICE / "build"
        target.mkdir()
        (target / "sentinel").write_text("existing")
        self.assertEqual(self.restore_cli(), "restored=false\n")
        self.assertEqual((target / "sentinel").read_text(), "existing")

    def test_pack_rejects_wrong_producer_and_symlinks(self):
        for changed in [{"RUNNER_ARCH": "X64"}, {"RUNNER_OS": "macOS"}, {"AGENT_SVID_NONCE_STORE": "memory"}]:
            with patch.dict(os.environ, self.env | changed), self.assertRaises(ValueError):
                MOD.pack(MOD.SERVICE, SHA, 123, 2, self.out, self.producer)
        (self.build / "quarkus-app/link").symlink_to("quarkus-run.jar")
        with patch.dict(os.environ, self.env), self.assertRaises(ValueError):
            MOD.pack(MOD.SERVICE, SHA, 123, 2, self.out, self.producer)



class ContextRuntimeInputProofTest(unittest.TestCase):
    def setUp(self):
        source = SOURCE.with_name('context-runtime-repackage-poc.py')
        spec = importlib.util.spec_from_file_location('context_runtime_repackage', source)
        self.poc = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.poc)
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.git('init', '-q')
        self.git('config', 'user.email', 'fixture@example.com')
        self.git('config', 'user.name', 'Fixture')
        self.git('config', 'commit.gpgsign', 'false')
        self.write(self.poc.RUNTIME_RECIPE, 'FROM example/jre@sha256:' + 'a' * 64 + '\n')
        self.write('openbank-context-service/src/main/App.kt', 'application')
        self.write('openbank-libs-runtime/src/main/Dependency.kt', 'dependency')
        self.write('build.gradle.kts', 'build inputs')
        self.base = self.commit()

    def git(self, *args):
        return subprocess.check_output(['git', '-C', str(self.root), *args], env={**os.environ,
                                       'GIT_CONFIG_NOSYSTEM': '1', 'GIT_CONFIG_GLOBAL': os.devnull}).decode().strip()

    def write(self, name, content):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)

    def commit(self):
        files = [str(path.relative_to(self.root)) for path in self.root.rglob('*')
                 if path.is_file() and '.git' not in path.relative_to(self.root).parts]
        self.git('add', '--', *files)
        self.git('commit', '-qm', 'fixture')
        return self.git('rev-parse', 'HEAD')

    def test_runtime_recipe_and_gitops_change_preserve_application_input_hash(self):
        self.write(self.poc.RUNTIME_RECIPE, 'FROM example/jre@sha256:' + 'b' * 64 + '\n')
        self.write('docs/design.md', 'documentation')
        self.write('openbank-infra/gitops/service.yaml', 'deployment')
        target = self.commit()
        plan = self.poc.plan(self.root, self.base, target)
        self.assertTrue(plan['applicationInputsEquivalent'])
        self.assertEqual(plan['candidateApplicationInputSha256'], plan['applicationInputSha256'])
        self.assertNotEqual(self.poc.runtime_identity(self.root, self.base)[2], plan['runtimeRecipeSha256'])
        self.assertEqual(plan['runtimeBase'], 'example/jre@sha256:' + 'b' * 64)
        self.assertFalse(plan['deploymentPerformed'])
        self.assertFalse(plan['published'])

    def test_application_shared_or_unknown_input_change_refuses_reuse(self):
        for path in ('openbank-context-service/src/main/App.kt', 'openbank-libs-runtime/src/main/Dependency.kt',
                     'build.gradle.kts', '.github/workflows/auto-deploy.yml', 'future-build-input'):
            with self.subTest(path=path):
                self.write(path, 'changed')
                target = self.commit()
                self.assertFalse(self.poc.plan(self.root, self.base, target)['applicationInputsEquivalent'])

    def test_invalid_or_nonancestor_sha_rejected(self):
        self.write('future-build-input', 'changed')
        target = self.commit()
        for old, new in (('main', target), (target, self.base), ('f' * 40, target)):
            with self.subTest(old=old, new=new), self.assertRaises(ValueError):
                self.poc.plan(self.root, old, new)

if __name__ == "__main__":
    unittest.main()
