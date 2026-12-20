#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Render an independently retained worker from an environment's reviewed API pod template.

Never applies resources or performs garbage collection. Commit generated output to the
reviewed environment GitOps source; for sandbox this is
`openbank-infra/gitops/components/payments`. Requires PyYAML.
"""
import argparse
import copy
import re
import sys

import yaml


APP_LABEL = "app.kubernetes.io/name"
OPA_IMAGE = (
    "docker.io/openpolicyagent/opa:1.23.3@sha256:"
    "012b67c82077e3cefb3e461a619d76f02edc1ecac8bb6c5eb1488946ecf92b74"
)

# Request validation of the record-only API. Retained workers serve no API.
API_ONLY_PREFIX = "OPENBANK_TRANSACTION_RECORD_ONLY_"


class NoAliasSafeDumper(yaml.SafeDumper):
    def ignore_aliases(self, data):
        return True


def render(source, image, legacy=False, recovery_token=None):
    if not re.fullmatch(r"[^\s@]+@sha256:[a-f0-9]{64}", image):
        raise ValueError("worker image must be pinned by its complete sha256 digest")
    if source.get("kind") != "Rollout" or source.get("metadata", {}).get("name") != "transaction-service":
        raise ValueError("source must be the reviewed transaction-service Rollout")
    digest = image.rsplit(":", 1)[1]
    name = f"transaction-worker-{'legacy-' if legacy else ''}{digest[:12]}"
    namespace = source["metadata"]["namespace"]
    template = copy.deepcopy(source["spec"]["template"])
    labels = template["metadata"].setdefault("labels", {})
    labels[APP_LABEL] = name
    labels["app.kubernetes.io/component"] = "temporal-worker"
    # Kubernetes label values are limited to 63 characters; full digest is an annotation/env value.
    annotations = template["metadata"].setdefault("annotations", {})
    annotations["openbank.tech/worker-image-digest"] = digest
    if recovery_token is not None:
        annotations["openbank.tech/worker-recovery-token"] = recovery_token
    for key in ("rollouts-pod-template-hash", "pod-template-hash"):
        labels.pop(key, None)
    containers = template["spec"]["containers"]
    for sidecar in containers:
        if sidecar["name"] == "opa":
            sidecar["image"] = OPA_IMAGE
    main = [c for c in containers if c["name"] == "transaction-service"]
    if len(main) != 1:
        raise ValueError("source must contain exactly one transaction-service container")
    container = main[0]
    container["image"] = image
    values = {
        "OPENBANK_TRANSACTION_WORKER_ENABLED": "true",
        "QUARKUS_SCHEDULER_ENABLED": "false",
        "OPENBANK_OUTBOX_DISPATCH_ENABLED": "false",
        "OPENBANK_OUTBOX_RETENTION_ENABLED": "false",
        "OPENBANK_TRANSACTION_WORKER_VERSIONING_ENABLED": str(not legacy).lower(),
    }
    if legacy:
        # The retained SDK 1.25.1 image still contains the payment-scheme-accepted consumer.
        # ADR-0108 removed that unused rail-settlement path and its ACL; do not revive either.
        # A properties file preserves the hyphenated channel name. Its env-var spelling is split by
        # SmallRye into mp.messaging.incoming.payment.scheme.accepted.enabled, discovering an
        # unconfigured channel named `payment` and aborting startup with SRMSG00071.
        values["QUARKUS_CONFIG_LOCATIONS"] = "/mnt/legacy-msg-config/override.properties"
    else:
        values.update({
            "OPENBANK_TRANSACTION_WORKER_VERSIONING_DEPLOYMENT_NAME": "payment-execution",
            "OPENBANK_TRANSACTION_WORKER_VERSIONING_BUILD_ID": digest,
        })
    # A retained image is pinned while the API moves on, so its migration history becomes shorter
    # than the schema's. The API Rollout alone migrates; a pinned worker must neither migrate nor
    # validate, or it cannot start after the next migration.
    values["QUARKUS_FLYWAY_MIGRATE_AT_START"] = "false"
    env = container.setdefault("env", [])
    prefix = "OPENBANK_TRANSACTION_WORKER_VERSIONING_"
    env[:] = [e for e in env if e["name"] not in values and not e["name"].startswith((prefix, API_ONLY_PREFIX))]
    env.extend({"name": key, "value": value} for key, value in values.items())
    template["spec"]["terminationGracePeriodSeconds"] = max(
        60, template["spec"].get("terminationGracePeriodSeconds", 0),
    )
    selector = {APP_LABEL: name}
    if all(labels.get(key) == value for key, value in source["spec"]["selector"]["matchLabels"].items()):
        raise ValueError("retained worker must not match the API Rollout selector")
    deployment = {
        "apiVersion": "apps/v1", "kind": "Deployment",
        "metadata": {"name": name, "namespace": namespace, "labels": selector},
        "spec": {
            "replicas": 1, "selector": {"matchLabels": selector},
            "strategy": {
                "type": "RollingUpdate",
                "rollingUpdate": {"maxSurge": 0, "maxUnavailable": 1},
            }, "template": template,
        },
    }
    resources = [deployment]
    # Workers poll outbound. Admit only observability on management; never expose the API listener.
    policy = {
        "apiVersion": "networking.k8s.io/v1", "kind": "NetworkPolicy",
        "metadata": {"name": name, "namespace": namespace},
        "spec": {
            "podSelector": {"matchLabels": selector}, "policyTypes": ["Ingress"],
            "ingress": [{
                "from": [{"namespaceSelector": {"matchLabels": {
                    "kubernetes.io/metadata.name": "observability",
                }}}],
                "ports": [{"protocol": "TCP", "port": 8085}],
            }],
        },
    }
    resources.append(policy)
    if legacy:
        config_map_name = f"{name}-msg-override"
        template["spec"].setdefault("volumes", []).append({
            "name": "legacy-msg-override", "configMap": {"name": config_map_name},
        })
        container.setdefault("volumeMounts", []).append({
            "name": "legacy-msg-override", "mountPath": "/mnt/legacy-msg-config", "readOnly": True,
        })
        resources.append({
            "apiVersion": "v1", "kind": "ConfigMap",
            "metadata": {"name": config_map_name, "namespace": namespace, "labels": selector},
            "data": {"override.properties": (
                "config_ordinal=500\n"
                "mp.messaging.incoming.payment-scheme-accepted.enabled=false\n"
            )},
        })
    return resources


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True, help="environment's reviewed multi-document Rollout YAML")
    parser.add_argument("--image", required=True, help="immutable image reference including @sha256:digest")
    parser.add_argument("--legacy", action="store_true", help="retain the original SDK 1.25.1 unversioned image")
    parser.add_argument("--recovery-token", help="change only the pod template to recover a replacement worker")
    args = parser.parse_args()
    with open(args.source, encoding="utf-8") as stream:
        matches = [d for d in yaml.safe_load_all(stream) if d and d.get("kind") == "Rollout"
                   and d.get("metadata", {}).get("name") == "transaction-service"]
    if len(matches) != 1:
        parser.error("source must contain exactly one transaction-service Rollout")
    try:
        resources = render(matches[0], args.image, args.legacy, args.recovery_token)
    except (KeyError, ValueError) as error:
        parser.error(str(error))
    yaml.dump_all(resources, sys.stdout, Dumper=NoAliasSafeDumper, sort_keys=False)


if __name__ == "__main__":
    main()
