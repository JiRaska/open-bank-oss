#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Integration tests for the narrow retained-worker preparation exception."""
import copy
import importlib.util
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gatelib  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
CHECK = ROOT / ".github/scripts/check-deploy-holds.py"
LEGACY = "4098cd84fd6c5fd39351c9fe6b94d57bb482fcb1e6e3c7a6874cbc655b4305d1"
CANDIDATE = "b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae"
SERVICE = "openbank-transaction-service"
REGISTRY = f"265175468565.dkr.ecr.eu-north-1.amazonaws.com/{SERVICE}"
WORKER_PATH = "openbank-infra/gitops/components/payments/transaction-temporal-workers.yaml"
API_PATH = "openbank-infra/gitops/components/payments/payments-services.yaml"


def load_script(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class DeployHoldPreparationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.repo = Path(self.temp.name)
        self.git_env = gatelib.hermetic_git_env()
        subprocess.run(["git", "init", "-q", self.repo], check=True, env=self.git_env)
        subprocess.run(["git", "-C", self.repo, "config", "user.email", "test@example.invalid"], check=True, env=self.git_env)
        subprocess.run(["git", "-C", self.repo, "config", "user.name", "Test"], check=True, env=self.git_env)
        self.write_rules()
        self.write(f"{SERVICE}/version.txt", "1.0.0\n")
        self.write(API_PATH, textwrap.dedent(f"""\
            apiVersion: argoproj.io/v1alpha1
            kind: Rollout
            metadata:
              name: transaction-service
            spec:
              template:
                spec:
                  containers:
                  - name: transaction-service
                    image: {REGISTRY}:sandbox-legacy
            """))
        self.commit("base")

    def tearDown(self):
        self.temp.cleanup()

    def write(self, relative, content):
        path = self.repo / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")

    def write_rules(self):
        self.write("openbank-libs/governance/rules.yaml", textwrap.dedent(f"""\
            schema_version: 1
            deploy_holds:
              services:
                {SERVICE}:
                  issue: '#13888'
                  reason: retained workers required
                  release_condition: deployed worker evidence required
                  approved_image: '{SERVICE}:sandbox-legacy@sha256:{LEGACY}'
                  worker_preparation:
                    issue: '#13888'
                    path: {WORKER_PATH}
                    images:
                    - '{REGISTRY}@sha256:{LEGACY}'
                    - '{REGISTRY}@sha256:{CANDIDATE}'
            """))

    def commit(self, message):
        subprocess.run(["git", "-C", self.repo, "add", "."], check=True, env=self.git_env)
        subprocess.run(["git", "-C", self.repo, "commit", "-qm", message], check=True, env=self.git_env)

    def check(self):
        return subprocess.run(
            ["python3", CHECK, "--root", self.repo, "--base", "HEAD~1"],
            text=True, capture_output=True, check=False,
        )

    def add_workers(self, images=(LEGACY, CANDIDATE)):
        documents = []
        for digest in images:
            documents.extend([
                {
                    "apiVersion": "apps/v1", "kind": "Deployment",
                    "metadata": {"name": f"transaction-worker-{digest[:12]}"},
                    "spec": {"template": {"spec": {"containers": [{
                        "name": "transaction-service", "image": f"{REGISTRY}@sha256:{digest}",
                    }]}}},
                },
                {"apiVersion": "networking.k8s.io/v1", "kind": "NetworkPolicy",
                 "metadata": {"name": f"transaction-worker-{digest[:12]}"}},
            ])
        self.write(WORKER_PATH, yaml.safe_dump_all(documents, sort_keys=False))
        self.commit("workers")

    def test_worker_only_preparation_allows_both_immutable_digests(self):
        self.add_workers()
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_candidate_api_rollout_remains_blocked(self):
        self.add_workers()
        api = self.repo / API_PATH
        api.write_text(api.read_text().replace("sandbox-legacy", f"sandbox-candidate@sha256:{CANDIDATE}"))
        self.commit("candidate API")
        result = self.check()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(API_PATH, result.stdout + result.stderr)
        self.assertIn("blocked pin change", result.stdout + result.stderr)

    def test_unlisted_worker_digest_remains_blocked(self):
        self.add_workers((LEGACY, "f" * 64))
        result = self.check()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(WORKER_PATH, result.stdout + result.stderr)

    def test_preparation_cannot_authorize_itself(self):
        rule_path = self.repo / "openbank-libs/governance/rules.yaml"
        rules = yaml.safe_load(rule_path.read_text())
        preparation = rules["deploy_holds"]["services"][SERVICE].pop("worker_preparation")
        rule_path.write_text(yaml.safe_dump(rules, sort_keys=False))
        self.commit("remove preparation")
        self.add_workers()
        rules = yaml.safe_load(rule_path.read_text())
        rules["deploy_holds"]["services"][SERVICE]["worker_preparation"] = preparation
        rule_path.write_text(yaml.safe_dump(rules, sort_keys=False))
        self.commit("self authorize preparation")
        result = self.check()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(WORKER_PATH, result.stdout + result.stderr)


class RendererPreparationContractTest(unittest.TestCase):
    def test_rendered_workers_exactly_match_retained_images_without_api_change(self):
        retained_images = [f"{REGISTRY}@sha256:{LEGACY}", f"{REGISTRY}@sha256:{CANDIDATE}"]
        renderer = load_script(
            "retained_worker_renderer",
            ROOT / "openbank-transaction-service/deploy/render-retained-worker.py",
        )
        payments = ROOT / "openbank-infra/gitops/components/payments/payments-services.yaml"
        documents = list(yaml.safe_load_all(payments.read_text()))
        rollout = next(d for d in documents if d and d.get("kind") == "Rollout"
                       and d.get("metadata", {}).get("name") == "transaction-service")
        original = copy.deepcopy(rollout)
        rendered = []
        for image in retained_images:
            rendered.extend(renderer.render(rollout, image, legacy=image.endswith(LEGACY)))
        actual = [
            container["image"]
            for resource in rendered if resource["kind"] == "Deployment"
            for container in resource["spec"]["template"]["spec"]["containers"]
            if container["name"] == "transaction-service"
        ]
        self.assertEqual(actual, retained_images)
        self.assertEqual(rollout, original)
        self.assertEqual(
            {resource["kind"] for resource in rendered},
            {"ConfigMap", "Deployment", "NetworkPolicy"},
        )


class CandidateApiBootContractTest(unittest.TestCase):
    image_pattern = re.compile(rf"^{re.escape(REGISTRY)}:sandbox-[0-9a-f]{{8}}@sha256:[0-9a-f]{{64}}$")

    def assert_boot_contract(self, container):
        # Auto-deploy advances the API pin independently of the retained worker images.
        self.assertRegex(container["image"], self.image_pattern)
        flyway = [entry for entry in container.get("env", [])
                  if entry.get("name") == "QUARKUS_FLYWAY_MIGRATE_AT_START"]
        self.assertEqual(flyway, [])

    def test_compatible_v1_api_owns_the_current_migration_history(self):
        payments = ROOT / "openbank-infra/gitops/components/payments/payments-services.yaml"
        documents = list(yaml.safe_load_all(payments.read_text()))
        rollout = next(d for d in documents if d and d.get("kind") == "Rollout"
                       and d.get("metadata", {}).get("name") == "transaction-service")
        container = next(c for c in rollout["spec"]["template"]["spec"]["containers"]
                         if c["name"] == "transaction-service")
        self.assert_boot_contract(container)

    def test_successor_image_keeps_the_boot_contract_and_invalid_states_fail(self):
        digest = "2c5377a08735e1bf56c0020e2365c1dc7baa7129eedc8f7e239eba35b7625263"
        valid = {"image": f"{REGISTRY}:sandbox-35e54f32@sha256:{digest}", "env": []}
        self.assert_boot_contract(valid)
        for image in (f"{REGISTRY}:sandbox-35e54f32", f"{REGISTRY}@sha256:{digest}"):
            with self.subTest(image=image), self.assertRaises(AssertionError):
                self.assert_boot_contract({**valid, "image": image})
        with self.assertRaises(AssertionError):
            self.assert_boot_contract({**valid, "env": [{
                "name": "QUARKUS_FLYWAY_MIGRATE_AT_START", "value": "false",
            }]})


if __name__ == "__main__":
    unittest.main()
