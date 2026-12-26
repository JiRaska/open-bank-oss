# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import copy
import importlib.util
from pathlib import Path
import re
import unittest

import yaml

spec = importlib.util.spec_from_file_location("renderer", Path(__file__).with_name("render-retained-worker.py"))
renderer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(renderer)


class RetainedWorkerTest(unittest.TestCase):
    def setUp(self):
        self.source = {
            "kind": "Rollout", "metadata": {"name": "transaction-service", "namespace": "synthetic"},
            "spec": {
                "selector": {"matchLabels": {renderer.APP_LABEL: "transaction-service"}},
                "template": {
                    "metadata": {"labels": {renderer.APP_LABEL: "transaction-service"}},
                    "spec": {"containers": [{
                        "name": "transaction-service", "image": "example.invalid/service:old",
                        "env": [{"name": "POSTGRES_PASSWORD", "valueFrom": {
                            "secretKeyRef": {"name": "synthetic-db", "key": "password"},
                        }}],
                        "volumeMounts": [{"name": "policy", "mountPath": "/policy"}],
                    }], "volumes": [{"name": "policy", "configMap": {"name": "synthetic-policy"}}]},
                },
            },
        }
        self.image = "example.invalid/service@sha256:" + "a" * 64

    def test_retention_is_independent_from_api_and_preserves_runtime_dependencies(self):
        original = copy.deepcopy(self.source)
        deployment, policy = renderer.render(self.source, self.image)
        self.assertEqual(self.source, original)
        self.assertNotEqual(deployment["spec"]["selector"], self.source["spec"]["selector"])
        pod = deployment["spec"]["template"]["spec"]
        container = pod["containers"][0]
        env = {e["name"]: e for e in container["env"]}
        self.assertEqual(env["POSTGRES_PASSWORD"], original["spec"]["template"]["spec"]["containers"][0]["env"][0])
        self.assertEqual(container["image"], self.image)
        self.assertEqual(env["OPENBANK_TRANSACTION_WORKER_VERSIONING_BUILD_ID"]["value"], "a" * 64)
        for key in ["QUARKUS_SCHEDULER_ENABLED", "OPENBANK_OUTBOX_DISPATCH_ENABLED",
                    "OPENBANK_OUTBOX_RETENTION_ENABLED", "QUARKUS_FLYWAY_MIGRATE_AT_START"]:
            self.assertEqual(env[key]["value"], "false")
        self.assertGreaterEqual(pod["terminationGracePeriodSeconds"], 60)
        self.assertEqual(deployment["spec"]["strategy"], {
            "type": "RollingUpdate",
            "rollingUpdate": {"maxSurge": 0, "maxUnavailable": 1},
        })
        self.assertEqual(policy["spec"]["ingress"][0]["ports"], [{"protocol": "TCP", "port": 8085}])

    def test_legacy_worker_keeps_unversioned_polling(self):
        resources = renderer.render(self.source, self.image, legacy=True)
        deployment = resources[0]
        pod = deployment["spec"]["template"]["spec"]
        env = {e["name"]: e for e in pod["containers"][0]["env"]}
        self.assertEqual(env["OPENBANK_TRANSACTION_WORKER_VERSIONING_ENABLED"]["value"], "false")
        self.assertNotIn("OPENBANK_TRANSACTION_WORKER_VERSIONING_BUILD_ID", env)
        self.assertNotIn("MP_MESSAGING_INCOMING_PAYMENT_SCHEME_ACCEPTED_ENABLED", env)
        self.assertEqual(env["QUARKUS_CONFIG_LOCATIONS"]["value"],
                         "/mnt/legacy-msg-config/override.properties")
        self.assertEqual(env["QUARKUS_FLYWAY_MIGRATE_AT_START"]["value"], "false")
        config_map = self.one_resource(resources, "ConfigMap")
        self.assertEqual(config_map["metadata"]["name"], deployment["metadata"]["name"] + "-msg-override")
        self.assertEqual(config_map["data"]["override.properties"],
                         "config_ordinal=500\n"
                         "mp.messaging.incoming.payment-scheme-accepted.enabled=false\n")
        self.assertIn({"name": "legacy-msg-override", "mountPath": "/mnt/legacy-msg-config",
                       "readOnly": True}, pod["containers"][0]["volumeMounts"])
        self.assertIn({"name": "legacy-msg-override", "configMap": {
            "name": deployment["metadata"]["name"] + "-msg-override",
        }}, pod["volumes"])

    @staticmethod
    def one_resource(resources, kind):
        matches = [resource for resource in resources if resource["kind"] == kind]
        if len(matches) != 1:
            raise AssertionError(f"expected one {kind}, found {len(matches)}")
        return matches[0]

    def test_recovery_token_changes_only_the_candidate_pod_template(self):
        default_resources = renderer.render(self.source, self.image)
        recovered_resources = renderer.render(
            self.source, self.image, recovery_token="2026-12-10T16:45:23Z",
        )
        default_annotations = default_resources[0]["spec"]["template"]["metadata"]["annotations"]
        recovered_annotations = recovered_resources[0]["spec"]["template"]["metadata"]["annotations"]
        self.assertNotIn("openbank.tech/worker-recovery-token", default_annotations)
        self.assertEqual(
            recovered_annotations["openbank.tech/worker-recovery-token"],
            "2026-12-10T16:45:23Z",
        )
        del recovered_annotations["openbank.tech/worker-recovery-token"]
        self.assertEqual(recovered_resources, default_resources)

    def test_candidate_does_not_receive_legacy_runtime_overrides(self):
        resources = renderer.render(self.source, self.image)
        pod = resources[0]["spec"]["template"]["spec"]
        env = {e["name"]: e for e in pod["containers"][0]["env"]}
        self.assertNotIn("MP_MESSAGING_INCOMING_PAYMENT_SCHEME_ACCEPTED_ENABLED", env)
        self.assertNotIn("QUARKUS_CONFIG_LOCATIONS", env)
        self.assertEqual(pod["volumes"], self.source["spec"]["template"]["spec"]["volumes"])
        self.assertEqual([r["kind"] for r in resources], ["Deployment", "NetworkPolicy"])

    def test_no_retained_worker_inherits_startup_migration(self):
        self.source["spec"]["template"]["spec"]["containers"][0]["env"].append(
            {"name": "QUARKUS_FLYWAY_MIGRATE_AT_START", "value": "true"})
        for legacy in (True, False):
            with self.subTest(legacy=legacy):
                pod = renderer.render(self.source, self.image, legacy=legacy)[0]["spec"]["template"]["spec"]
                flyway = [e for e in pod["containers"][0]["env"] if e["name"].startswith("QUARKUS_FLYWAY_")]
                self.assertEqual(flyway, [{"name": "QUARKUS_FLYWAY_MIGRATE_AT_START", "value": "false"}])

    def test_no_retained_worker_receives_api_only_record_bindings(self):
        self.source["spec"]["template"]["spec"]["containers"][0]["env"].append(
            {"name": "OPENBANK_TRANSACTION_RECORD_ONLY_FACTORING_BINDINGS", "value": "CREDIT:synthetic"})
        for legacy in (True, False):
            with self.subTest(legacy=legacy):
                pod = renderer.render(self.source, self.image, legacy=legacy)[0]["spec"]["template"]["spec"]
                names = [e["name"] for e in pod["containers"][0]["env"]]
                self.assertIn("POSTGRES_PASSWORD", names)
                self.assertFalse([n for n in names if n.startswith("OPENBANK_TRANSACTION_RECORD_ONLY_")])

    def test_different_images_have_separate_retained_deployments(self):
        a = renderer.render(self.source, self.image)[0]
        b = renderer.render(self.source, "example.invalid/service@sha256:" + "b" * 64)[0]
        self.assertNotEqual(a["metadata"]["name"], b["metadata"]["name"])
        self.assertNotEqual(a["spec"]["selector"], b["spec"]["selector"])

    def test_worker_opa_sidecar_uses_the_reviewed_digest_pin(self):
        self.source["spec"]["template"]["spec"]["containers"].append({
            "name": "opa", "image": "docker.io/openpolicyagent/opa:1.23.3", "args": ["run"],
        })
        deployment, _ = renderer.render(self.source, self.image)
        opa = next(c for c in deployment["spec"]["template"]["spec"]["containers"]
                   if c["name"] == "opa")
        self.assertEqual(
            opa,
            {
                "name": "opa",
                "image": "docker.io/openpolicyagent/opa:1.23.3@sha256:"
                         "012b67c82077e3cefb3e461a619d76f02edc1ecac8bb6c5eb1488946ecf92b74",
                "args": ["run"],
            },
        )

    def test_mutable_image_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "complete sha256"):
            renderer.render(self.source, "example.invalid/service:latest")


class EnvironmentWorkerManifestTest(unittest.TestCase):
    repo = Path(__file__).resolve().parents[2]
    legacy_digest = "4098cd84fd6c5fd39351c9fe6b94d57bb482fcb1e6e3c7a6874cbc655b4305d1"
    candidate_digest = "b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae"
    registry = "265175468565.dkr.ecr.eu-north-1.amazonaws.com/openbank-transaction-service"
    candidate_recovery_token = "2026-12-10T16:45:23Z"
    # Literals on purpose: they name images built before the refund code, whichever worker comes next.
    workers_before_refunds = frozenset({
        "4098cd84fd6c5fd39351c9fe6b94d57bb482fcb1e6e3c7a6874cbc655b4305d1",
        "b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae",
    })

    def setUp(self):
        payments = self.repo / "openbank-infra/gitops/components/payments"
        with (payments / "payments-services.yaml").open(encoding="utf-8") as stream:
            self.api_documents = [doc for doc in yaml.safe_load_all(stream) if doc]
        with (payments / "transaction-temporal-workers.yaml").open(encoding="utf-8") as stream:
            self.worker_documents = [doc for doc in yaml.safe_load_all(stream) if doc]
        self.rollout = self.one(self.api_documents, "Rollout", "transaction-service")
        self.api_services = [
            doc for doc in self.api_documents
            if doc["kind"] == "Service" and doc["metadata"]["name"].startswith("transaction-service")
        ]
        self.workers = {
            name: self.one(self.worker_documents, "Deployment", name)
            for name in (
                f"transaction-worker-legacy-{self.legacy_digest[:12]}",
                f"transaction-worker-{self.candidate_digest[:12]}",
            )
        }

    @staticmethod
    def one(documents, kind, name):
        matches = [
            doc for doc in documents
            if doc["kind"] == kind and doc["metadata"]["name"] == name
        ]
        if len(matches) != 1:
            raise AssertionError(f"expected one {kind}/{name}, found {len(matches)}")
        return matches[0]

    @staticmethod
    def container(workload):
        return next(c for c in workload["spec"]["template"]["spec"]["containers"]
                    if c["name"] == "transaction-service")

    @staticmethod
    def env(workload):
        return {entry["name"]: entry.get("value") for entry in
                EnvironmentWorkerManifestTest.container(workload)["env"]}

    def test_environment_retains_two_immutable_workers_and_api_only_rollout(self):
        expected = {
            f"transaction-worker-legacy-{self.legacy_digest[:12]}": (
                f"{self.registry}@sha256:{self.legacy_digest}", self.legacy_digest, True,
            ),
            f"transaction-worker-{self.candidate_digest[:12]}": (
                f"{self.registry}@sha256:{self.candidate_digest}", self.candidate_digest, False,
            ),
        }
        self.assertEqual(set(self.workers), set(expected))
        api_pod = self.rollout["spec"]["template"]["spec"]
        for name, (image, digest, legacy) in expected.items():
            with self.subTest(worker=name):
                worker = self.workers[name]
                selector = worker["spec"]["selector"]["matchLabels"]
                pod = worker["spec"]["template"]["spec"]
                labels = worker["spec"]["template"]["metadata"]["labels"]
                annotations = worker["spec"]["template"]["metadata"]["annotations"]
                self.assertEqual(self.container(worker)["image"], image)
                self.assertEqual(annotations["openbank.tech/worker-image-digest"], digest)
                self.assertEqual(selector, {renderer.APP_LABEL: name})
                self.assertEqual(labels[renderer.APP_LABEL], name)
                self.assertEqual(labels["app.kubernetes.io/component"], "temporal-worker")
                self.assertEqual(worker["spec"]["replicas"], 1)
                self.assertEqual(worker["spec"]["strategy"], {
                    "type": "RollingUpdate",
                    "rollingUpdate": {"maxSurge": 0, "maxUnavailable": 1},
                })
                self.assertGreaterEqual(pod["terminationGracePeriodSeconds"], 60)
                expected_volumes = copy.deepcopy(api_pod["volumes"])
                if legacy:
                    expected_volumes.append({"name": "legacy-msg-override", "configMap": {
                        "name": name + "-msg-override",
                    }})
                self.assertEqual(pod["volumes"], expected_volumes)
                worker_opa = next(c for c in pod["containers"] if c["name"] == "opa")
                api_opa = copy.deepcopy(next(c for c in api_pod["containers"] if c["name"] == "opa"))
                api_opa["image"] = (
                    "docker.io/openpolicyagent/opa:1.23.3@sha256:"
                    "012b67c82077e3cefb3e461a619d76f02edc1ecac8bb6c5eb1488946ecf92b74"
                )
                self.assertEqual(worker_opa, api_opa)
                self.assertIn({"name": "management", "containerPort": 8085},
                              self.container(worker)["ports"])
                values = self.env(worker)
                self.assertEqual(values["OPENBANK_TRANSACTION_WORKER_ENABLED"], "true")
                self.assertEqual(values["OPENBANK_TEMPORAL_TASK_QUEUE"], "openbank-payment-execution")
                for key in ("QUARKUS_SCHEDULER_ENABLED", "OPENBANK_OUTBOX_DISPATCH_ENABLED",
                            "OPENBANK_OUTBOX_RETENTION_ENABLED", "QUARKUS_FLYWAY_MIGRATE_AT_START"):
                    self.assertEqual(values[key], "false")
                self.assertEqual(values["OPENBANK_TRANSACTION_WORKER_VERSIONING_ENABLED"],
                                 "false" if legacy else "true")
                if legacy:
                    self.assertNotIn("OPENBANK_TRANSACTION_WORKER_VERSIONING_BUILD_ID", values)
                    self.assertNotIn("MP_MESSAGING_INCOMING_PAYMENT_SCHEME_ACCEPTED_ENABLED", values)
                    self.assertEqual(values["QUARKUS_CONFIG_LOCATIONS"],
                                     "/mnt/legacy-msg-config/override.properties")
                else:
                    self.assertNotIn("QUARKUS_CONFIG_LOCATIONS", values)
                    self.assertEqual(values["OPENBANK_TRANSACTION_WORKER_VERSIONING_DEPLOYMENT_NAME"],
                                     "payment-execution")
                    self.assertEqual(values["OPENBANK_TRANSACTION_WORKER_VERSIONING_BUILD_ID"], digest)

        # Auto-deploy advances only the API; retained worker Deployments stay immutable.
        self.assertRegex(
            self.container(self.rollout)["image"],
            rf"^{re.escape(self.registry)}:sandbox-[0-9a-f]{{8}}@sha256:[0-9a-f]{{64}}$",
        )
        api_env = self.env(self.rollout)
        self.assertEqual(api_env["OPENBANK_TRANSACTION_WORKER_ENABLED"], "false")
        self.assertEqual(api_env["OPENBANK_TEMPORAL_ENABLED"], "true")
        # The separately deployed outbox-v2 pause survives compatible-v1; re-enable is a later PR.
        self.assertEqual(api_env["OPENBANK_OUTBOX_DISPATCH_ENABLED"], "false")
        self.assertEqual(sum(e.get("name") == "OPENBANK_OUTBOX_DISPATCH_ENABLED"
                             for e in self.container(self.rollout).get("env", [])), 1)
        self.assertNotIn("QUARKUS_FLYWAY_MIGRATE_AT_START", api_env)

    def rerender_message(self):
        payments = "openbank-infra/gitops/components/payments"
        render = ("python3 openbank-transaction-service/deploy/render-retained-worker.py "
                  f"--source {payments}/payments-services.yaml")
        # The dump drops the comment by which gen-transaction-opa-bundle.sh finds the annotation.
        marker = "s/(policy-checksum: )[^0-9a-f]?([0-9a-f]+)[^0-9a-f]?$/\\1\"\\2\" # transaction-opa-bundle/"
        return (
            "\nThe committed worker manifest differs from the renderer output for the API template. "
            "For a policy change run .github/scripts/regen-derived.sh, which stamps both files. "
            "For any other API template change, run from the repository root and review:\n"
            f"{{ {render} --legacy --image {self.registry}@sha256:{self.legacy_digest}; echo ---; "
            f"{render} --image {self.registry}@sha256:{self.candidate_digest} "
            f"--recovery-token {self.candidate_recovery_token}; }} "
            f"| sed -E '{marker}' "
            f"> {payments}/transaction-temporal-workers.yaml\n"
        )

    def test_committed_workers_match_renderer_for_current_api_template(self):
        expected = []
        for digest, legacy in ((self.legacy_digest, True), (self.candidate_digest, False)):
            expected.extend(renderer.render(
                copy.deepcopy(self.rollout),
                f"{self.registry}@sha256:{digest}",
                legacy=legacy,
                recovery_token=None if legacy else self.candidate_recovery_token,
            ))
        self.assertEqual(self.worker_documents, expected, self.rerender_message())

    def refund_switch_refusal(self, api_env, digests):
        """Refunds end in a workflow activity, so the switch needs a worker that has its code."""
        if api_env.get("DISPUTE_REFUND_BOOKING_ENABLED") != "true" or set(digests) - self.workers_before_refunds:
            return None
        return ("DISPUTE_REFUND_BOOKING_ENABLED needs a retained worker built after the refund change, and it "
                "must be Current in Temporal: docs/runbooks/unauthorised-payment-refund.md")

    def test_refund_switch_stays_off_while_every_worker_predates_refunds(self):
        digests = [doc["spec"]["template"]["metadata"]["annotations"]["openbank.tech/worker-image-digest"]
                   for doc in self.worker_documents if doc["kind"] == "Deployment"]
        self.assertGreaterEqual(len(digests), 2)
        self.assertIsNone(self.refund_switch_refusal(self.env(self.rollout), digests))

        on = {"DISPUTE_REFUND_BOOKING_ENABLED": "true"}
        old = sorted(self.workers_before_refunds)
        self.assertIn("built after the refund change", self.refund_switch_refusal(on, old))
        self.assertIsNone(self.refund_switch_refusal(on, old + ["a" * 64]))

        # The new worker replaces the candidate, and the constants above move with the manifest.
        self.legacy_digest, self.candidate_digest = self.candidate_digest, "a" * 64
        self.assertIsNone(self.refund_switch_refusal(on, [self.legacy_digest, self.candidate_digest]))

    def test_worker_yaml_has_no_aliases_for_security_inventory(self):
        text = (self.repo / "openbank-infra/gitops/components/payments" /
                "transaction-temporal-workers.yaml").read_text(encoding="utf-8")
        aliases = [token for token in yaml.scan(text)
                   if isinstance(token, (yaml.AliasToken, yaml.AnchorToken))]
        self.assertEqual(aliases, [])

    def test_owner_activation_preserves_the_separate_outbox_pause(self):
        runbook = (self.repo / "openbank-transaction-service/src/main/resources/docs" /
                   "temporal-worker-versioning.en.md").read_text(encoding="utf-8")
        self.assertNotIn("OPENBANK_OUTBOX_DISPATCH_ENABLED=true", runbook)
        self.assertIn("exactly one effective `OPENBANK_OUTBOX_DISPATCH_ENABLED=false`", runbook)
        self.assertIn("separate re-enable PR", runbook)

    def test_workers_are_not_api_endpoints_and_rollout_waits_for_owner(self):
        self.assertEqual(len(self.api_services), 2)
        for name, worker in self.workers.items():
            with self.subTest(worker=name):
                selector = worker["spec"]["selector"]["matchLabels"]
                for service in self.api_services:
                    self.assertNotEqual(service["spec"]["selector"][renderer.APP_LABEL],
                                        selector[renderer.APP_LABEL])
                policy = self.one(self.worker_documents, "NetworkPolicy", name)
                self.assertEqual(policy["spec"]["podSelector"], {"matchLabels": selector})
                self.assertEqual(policy["spec"]["policyTypes"], ["Ingress"])
                self.assertEqual(policy["spec"]["ingress"], [{
                    "from": [{"namespaceSelector": {"matchLabels": {
                        "kubernetes.io/metadata.name": "observability",
                    }}}],
                    "ports": [{"protocol": "TCP", "port": 8085}],
                }])
        canary = self.rollout["spec"]["strategy"]["canary"]
        self.assertEqual(canary["steps"][0], {"pause": {}})
        self.assertEqual(canary["steps"][1], {"setWeight": 10})
        self.assertEqual(canary["analysis"]["startingStep"], 2)

        monitor_path = (self.repo / "openbank-infra/gitops/components/observability" /
                        "podmonitor-openbank-services.yaml")
        monitor = yaml.safe_load(monitor_path.read_text(encoding="utf-8"))
        self.assertIn("payments", monitor["spec"]["namespaceSelector"]["matchNames"])
        self.assertTrue(any(endpoint.get("port") == "management"
                            for endpoint in monitor["spec"]["podMetricsEndpoints"]))


if __name__ == "__main__":
    unittest.main()
