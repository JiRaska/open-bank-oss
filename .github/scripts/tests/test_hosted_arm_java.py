# SPDX-License-Identifier: Apache-2.0
"""Exercise the hosted ARM image layout without a JVM or a network."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

import yaml


ROOT = Path(__file__).resolve().parents[3]
HELPER = ROOT / ".github/scripts/service-ci-steps/prepare-hosted-arm-java.sh"


class HostedArmJavaTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.cache = self.root / "Java_Temurin-Hotspot_jdk"

    def jdk(self, major, key="x64", arch="aarch64"):
        # The hosted installer links its toolcache entry to an OS package.
        home = self.root / f"temurin-{major}-jdk-arm64"
        (home / "bin").mkdir(parents=True)
        for tool in ("java", "javac"):
            binary = home / "bin" / tool
            binary.touch(mode=0o755)
        (home / "release").write_text(
            f'IMPLEMENTOR="Eclipse Adoptium"\nOS_ARCH="{arch}"\nJAVA_VERSION="{major}.0.3"\n'
        )
        version = self.cache / f"{major}.0.3-9.0.LTS"
        version.mkdir(parents=True)
        (version / key).symlink_to(home, target_is_directory=True)
        (version / f"{key}.complete").touch()
        return version

    def prepare(self, expect_success=True):
        result = subprocess.run(
            ["bash", str(HELPER)], env={**os.environ, "RUNNER_TOOL_CACHE": str(self.root)},
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(result.returncode == 0, expect_success, result.stderr)

    def test_native_toolcache_entries_point_to_both_complete_image_jdks(self):
        versions = [self.jdk(major) for major in (21, 25)]
        self.prepare()
        self.prepare()
        for directory in versions:
            self.assertTrue((directory / "aarch64.complete").is_file())
            self.assertTrue((directory / "aarch64").samefile(directory / "x64"))
            self.assertTrue((directory / "x64.complete").is_file())

    def test_native_image_needs_no_alias(self):
        versions = [self.jdk(major, key="aarch64") for major in (21, 25)]
        self.prepare()
        for directory in versions:
            self.assertFalse((directory / "x64").exists())

    def test_incomplete_or_unexpected_image_cannot_claim_a_cache_hit(self):
        for defect in ("x64.complete", "x64/bin/java", "x64/bin/javac", "x64/release"):
            with self.subTest(defect=defect), tempfile.TemporaryDirectory() as d:
                self.root = Path(d)
                self.cache = self.root / "Java_Temurin-Hotspot_jdk"
                version = self.jdk(21)
                self.jdk(25)
                (version / defect).unlink()
                self.prepare(False)
                self.assertFalse((version / "aarch64.complete").exists())

    def test_rejects_non_native_image(self):
        version = self.jdk(21, arch="x86_64")
        self.jdk(25)
        self.prepare(False)
        self.assertFalse((version / "aarch64").exists())

    def test_does_not_replace_an_incomplete_native_install(self):
        version = self.jdk(21)
        self.jdk(25)
        (version / "aarch64").symlink_to("missing")
        self.prepare(False)
        self.assertEqual(os.readlink(version / "aarch64"), "missing")
        self.assertFalse((version / "aarch64.complete").exists())

    def test_wrong_version_or_distribution_is_not_published(self):
        version = self.jdk(21)
        self.jdk(25)
        release = version / "x64/release"
        original = release.read_text()
        for bad in (original.replace("21.0.3", "17.0.4"), original.replace("Eclipse Adoptium", "Other")):
            release.write_text(bad)
            self.prepare(False)
            self.assertFalse((version / "aarch64").exists())

    def image_update(self, major, patch):
        directory = self.jdk(major).rename(self.cache / f"{major}.0.{patch}-2")
        release = directory / "x64/release"
        full = f"{major}.0.{patch}.1"
        release.write_text(
            release.read_text().replace(f"{major}.0.3", full)
            + f'SEMANTIC_VERSION="{full}+2"\n'
        )
        return directory

    def test_hosted_arm_cpu_update_keys(self):
        directories = [self.image_update(21, 13), self.image_update(25, 5)]
        self.prepare()
        self.prepare()
        for directory in directories:
            self.assertTrue((directory / "aarch64").samefile(directory / "x64"))
            self.assertTrue((directory / "aarch64.complete").is_file())

    def test_short_key_must_match_full_image_release_and_build(self):
        directory = self.image_update(21, 13)
        self.image_update(25, 5)
        release = directory / "x64/release"
        original = release.read_text()
        for bad in ("21.0.13.2+2", "21.0.13.1+3", "21.0.13.1+2-ea", ""):
            with self.subTest(version=bad):
                release.write_text(original.replace("21.0.13.1+2", bad))
                self.prepare(False)
                self.assertFalse((directory / "aarch64").exists())
                self.assertFalse((directory / "aarch64.complete").exists())
        release.write_text(original.replace("21.0.13.1", "21.0.14.1"))
        self.prepare(False)
        self.assertFalse((directory / "aarch64.complete").exists())

    def test_missing_25_does_not_fall_back_to_21(self):
        self.jdk(21)
        self.prepare(False)

    def test_unstable_directory_is_not_advertised_as_a_stable_jdk(self):
        version = self.jdk(21)
        self.jdk(25)
        version.rename(self.cache / "21.0.3-ea")
        self.prepare(False)
        self.assertFalse((self.cache / "21.0.3-ea/aarch64.complete").exists())

    def test_setup_order_and_hosted_scope(self):
        for name in ("_service-ci-push-lane", "_service-ci-build", "_service-ci-pr"):
            steps = yaml.safe_load((ROOT / f".github/workflows/{name}.yml").read_text())["jobs"]["build"]["steps"]
            setup = next(i for i, step in enumerate(steps) if step.get("uses", "").startswith("actions/setup-java@"))
            probe = steps[setup - 1]
            self.assertIn(HELPER.name, probe["run"])
            self.assertEqual(probe["if"], "runner.environment == 'github-hosted' && runner.os == 'Linux' && runner.arch == 'ARM64'")
            self.assertEqual(steps[0]["with"]["egress-policy"], "block")
            self.assertEqual(steps[setup]["with"]["java-version"].split(), ["21", "25"])
            self.assertEqual(steps[setup]["with"]["distribution"], "temurin")
