#!/usr/bin/env python3
"""Exercise new component registration against isolated fixture repositories."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parent


class BootstrapTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.scripts = self.root / ".github" / "scripts"
        self.scripts.mkdir(parents=True)
        for name in ("bootstrap-release-component.py", "gen-release-registry.py"):
            shutil.copyfile(SCRIPTS / name, self.scripts / name)
        (self.root / ".release-please-manifest.json").write_text("{}\n")
        (self.root / "release-please-config.json").write_text('{\n  "packages": {}\n}\n')
        self.component = self.root / "openbank-example-service"
        self.component.mkdir()
        (self.component / "build.gradle.kts").touch()
        self.addCleanup(self.tmp.cleanup)

    def run_bootstrap(self, component="openbank-example-service"):
        return subprocess.run(
            [sys.executable, str(self.scripts / "bootstrap-release-component.py"), component],
            capture_output=True, text=True, check=False,
        )

    def test_creates_marker_and_autoheal_can_register_it(self):
        manifest_path = self.root / ".release-please-manifest.json"
        config_path = self.root / "release-please-config.json"
        before = (manifest_path.read_bytes(), config_path.read_bytes())
        self.assertEqual(self.run_bootstrap().returncode, 0)
        self.assertEqual((self.component / "version.txt").read_text(), "0.1.0\n")
        self.assertEqual((manifest_path.read_bytes(), config_path.read_bytes()), before)
        generator = self.scripts / "gen-release-registry.py"
        subprocess.run([sys.executable, str(generator), "--write"], check=True, capture_output=True)
        manifest = json.loads(manifest_path.read_text())
        config = json.loads(config_path.read_text())
        self.assertEqual(manifest, {"openbank-example-service": "0.1.0"})
        self.assertEqual(config["packages"]["openbank-example-service"]["component"], "example-service")
        self.assertNotEqual(self.run_bootstrap().returncode, 0)
        self.assertEqual((self.component / "version.txt").read_text(), "0.1.0\n")

    def test_competing_bootstraps_never_replace_the_winner(self):
        command = [sys.executable, str(self.scripts / "bootstrap-release-component.py"), "openbank-example-service"]
        processes = [subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE) for _ in range(2)]
        for process in processes:
            process.communicate(timeout=30)
        self.assertEqual(sorted(process.returncode for process in processes), [0, 1])
        self.assertEqual((self.component / "version.txt").read_text(), "0.1.0\n")
        self.assertEqual(sorted(p.name for p in self.component.iterdir()), ["build.gradle.kts", "version.txt"])

    def test_refuses_unrelated_unregistered_marker_and_invalid_paths(self):
        other = self.root / "openbank-unrelated-service"
        other.mkdir()
        (other / "version.txt").write_text("1.2.3\n")
        self.assertNotEqual(self.run_bootstrap().returncode, 0)
        self.assertFalse((self.component / "version.txt").exists())
        self.assertNotEqual(self.run_bootstrap("../outside").returncode, 0)
        self.assertNotEqual(self.run_bootstrap("openbank-missing-service").returncode, 0)
        (self.root / "openbank-linked-service").symlink_to(self.component, target_is_directory=True)
        self.assertNotEqual(self.run_bootstrap("openbank-linked-service").returncode, 0)

    def test_refuses_deliberately_unenrolled_modules(self):
        # Real directory names kept off the release train: shared library, generated
        # client, and the DST harness. Each has build.gradle.kts and no version.txt.
        for name in ("openbank-libs", "openbank-client-account", "openbank-simulation"):
            module = self.root / name
            module.mkdir()
            (module / "build.gradle.kts").touch()
            result = self.run_bootstrap(name)
            self.assertNotEqual(result.returncode, 0, name)
            self.assertFalse((module / "version.txt").exists(), name)
            self.assertIn("not enrolled on the release train", result.stderr)
        self.assertFalse((self.component / "version.txt").exists())




if __name__ == "__main__":
    unittest.main()
