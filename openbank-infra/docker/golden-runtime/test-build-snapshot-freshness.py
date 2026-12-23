#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Exercise the shared runtime helper at every real caller's argument shape."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
BUILDER = Path(".github/scripts/build-golden-runtime.sh")
CALLER_COUNTS = {
    ".github/workflows/auto-deploy.yml": 1,
    ".github/workflows/communication-image-only.yml": 1,
    ".github/workflows/ghcr-publish.yml": 3,
    ".github/workflows/golden-runtime.yml": 1,
    ".github/workflows/onnx-serving-smoke.yml": 1,
    ".github/scripts/transaction-compat-oci.py": 1,
    "openbank-infra/scripts/build-push-service.sh": 1,
}


class SnapshotBuildFreshness(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.builder = self.root / BUILDER
        self.builder.parent.mkdir(parents=True)
        shutil.copyfile(ROOT / BUILDER, self.builder)
        context = self.root / "openbank-infra/docker/golden-runtime"
        context.mkdir(parents=True)
        (context / "Dockerfile").touch()
        (context / "check-debian-snapshot-freshness.py").touch()
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.calls = self.root / "calls"
        self.env = {**os.environ, "PATH": f"{self.bin}:{os.environ['PATH']}", "CALLS": str(self.calls)}
        for name in ("CI", "GITHUB_ACTIONS", "PLATFORM"):
            self.env.pop(name, None)
        self.stub("python3", '''#!/bin/sh
printf 'checker %s\\n' "$*" >> "$CALLS"
exit "${CHECK_RESULT:-0}"
''')
        self.stub("docker", '''#!/bin/sh
printf 'docker %s\\n' "$*" >> "$CALLS"
for arg in "$@"; do
  case "$arg" in
    type=oci,dest=*) tar -cf "${arg#type=oci,dest=}" -T /dev/null ;;
    /bin/sh) exit 1 ;;
    -XshowSettings:properties) printf '%s\\n' 'native.encoding = UTF-8' 'sun.jnu.encoding = UTF-8' ;;
  esac
done
''')

    def stub(self, name, text):
        path = self.bin / name
        path.write_text(text)
        path.chmod(0o755)

    def run_builder(self, args, **env):
        self.calls.unlink(missing_ok=True)
        result = subprocess.run(["bash", str(self.builder), *args], env={**self.env, **env},
                                capture_output=True, text=True, check=False)
        return result, self.calls.read_text().splitlines() if self.calls.exists() else []

    def test_exact_caller_inventory(self):
        # Count actual shell and Python calls (path-trigger references are not calls).
        pattern = re.compile(r"^\s*(?:bash\s+[^\n]*build-golden-runtime\.sh|run\('bash',\s*str\(TOOLS / 'build-golden-runtime\.sh'\))", re.MULTILINE)
        found = {}
        for directory in (".github/workflows", ".github/scripts", "openbank-infra/scripts"):
            for path in (ROOT / directory).rglob("*"):
                if path.suffix not in (".yml", ".yaml", ".sh", ".py") or not path.is_file():
                    continue
                if path.relative_to(ROOT) == BUILDER:
                    continue
                text = path.read_text(errors="replace")
                count = len(pattern.findall(text))
                if count:
                    found[str(path.relative_to(ROOT))] = count
                    self.assertNotIn("--historical-rebuild", text, str(path))
        self.assertEqual(found, CALLER_COUNTS)

    def test_release_callers_fail_closed_before_docker(self):
        for name, args in self.caller_args().items():
            with self.subTest(caller=name):
                result, calls = self.run_builder(args, CHECK_RESULT="1", CI="true")
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertEqual(len(calls), 1)
                self.assertTrue(calls[0].startswith("checker "))
                self.assertNotIn("--allow-expired", calls[0])
                self.assertFalse(any(line.startswith("docker ") for line in calls))
                if "--oci-dir" in args:
                    self.assertFalse(Path(args[args.index("--oci-dir") + 1]).exists())

    def test_fresh_callers_keep_normal_outputs(self):
        for name, args in self.caller_args().items():
            with self.subTest(caller=name):
                result, calls = self.run_builder(args, CI="true")
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertTrue(calls[0].startswith("checker "))
                self.assertNotIn("--allow-expired", calls[0])
                self.assertTrue(any("docker buildx build" in line for line in calls[1:]))
                if "--oci-dir" in args:
                    out = Path(args[args.index("--oci-dir") + 1])
                    self.assertTrue((out / "runtime").is_dir())
                    self.assertTrue((out / "debug").is_dir())

    def caller_args(self):
        def layout(name, platform, *other):
            return ["--platform", platform, "--oci-dir", str(self.root / name), *other]
        return {
            "auto-deploy": layout("auto", "linux/arm64"),
            "communication-image-only": layout("communication", "linux/arm64"),
            "ghcr-multiarch": layout("ghcr", "linux/amd64,linux/arm64", "--no-load"),
            "ghcr-amd64": ["--platform", "linux/amd64", "--load"],
            "ghcr-arm64": ["--platform", "linux/arm64", "--load"],
            "golden-runtime": layout("golden", "linux/amd64"),
            "onnx-serving-smoke": layout("onnx", "linux/amd64"),
            "transaction-compat-oci": layout("transaction", "linux/arm64"),
            "build-push-service": layout("local-push", "linux/arm64"),
        }

    def test_local_push_also_fails_without_ci(self):
        args = self.caller_args()["build-push-service"]
        result, calls = self.run_builder(args, CHECK_RESULT="1")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(len(calls), 1)
        self.assertNotIn("--allow-expired", calls[0])

    def test_historical_rebuild_is_quarantined(self):
        out = self.root / "archive"
        args = ["--historical-rebuild", "--no-load", "--oci-dir", str(out), "--platform", "linux/arm64"]
        result, calls = self.run_builder(args)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue(calls[0].endswith(" --allow-expired"))
        self.assertEqual(len(calls), 3)
        self.assertTrue(all("--load" not in call and " -t " not in call for call in calls[1:]))
        self.assertTrue((out / "historical-runtime").is_dir())
        self.assertTrue((out / "historical-debug").is_dir())
        self.assertFalse((out / "runtime").exists())
        self.assertFalse((out / "debug").exists())
        result, calls = self.run_builder(args)
        self.assertEqual(result.returncode, 2)
        self.assertEqual(calls, [])

    def test_historical_rebuild_rejects_ci_and_normal_output(self):
        out = self.root / "archive"
        args = ["--historical-rebuild", "--no-load", "--oci-dir", str(out)]
        invalid = ((args, {"CI": "true"}), (args, {"GITHUB_ACTIONS": "true"}),
                   (["--historical-rebuild", "--no-load"], {}),
                   (["--historical-rebuild", "--oci-dir", str(out)], {}))
        for arguments, env in invalid:
            with self.subTest(arguments=arguments, env=env):
                result, calls = self.run_builder(arguments, **env)
                self.assertEqual(result.returncode, 2)
                self.assertEqual(calls, [])
                self.assertFalse(out.exists())

    def test_historical_rebuild_still_checks_snapshot_integrity(self):
        out = self.root / "archive"
        result, calls = self.run_builder(["--historical-rebuild", "--no-load", "--oci-dir", str(out)], CHECK_RESULT="1")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(len(calls), 1)
        self.assertTrue(calls[0].endswith(" --allow-expired"))
        self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()
