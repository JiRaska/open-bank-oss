#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Select and revalidate the exact Ready Pod used by the DR trial-balance check."""
import json
import re
import sys

SELECTOR = {"app.kubernetes.io/name": "ledger-service-dr-check"}
IMAGE_REFERENCE = re.compile(
    r"^(?:[a-z0-9]+(?:[.-][a-z0-9]+)*(?::[0-9]+)?/)?"
    r"[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*"
    r"(?:/[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*)*"
    r"(?::[A-Za-z0-9_][A-Za-z0-9_.-]{0,127})?@sha256:([a-f0-9]{64})$"
)


class Rejected(Exception):
    pass


def require(condition, reason):
    if not condition:
        raise Rejected(reason)


def repository(reference):
    value = reference.split("@", 1)[0]
    return re.sub(r":[^/:]+$", "", value)


def requested_digest(reference):
    require(len(reference) <= 512 and IMAGE_REFERENCE.fullmatch(reference) is not None,
            "requested image must be a canonical repository[:tag]@sha256 reference")
    return reference.rsplit("@sha256:", 1)[1]


def runtime_digest(image_id, expected_image):
    requested_digest(expected_image)
    match = re.fullmatch(r"(?:[a-z][a-z0-9+.-]*://)?(.+)@sha256:([a-f0-9]{64})", image_id)
    require(match is not None, "runtime imageID lacks a repository-qualified SHA-256 digest")
    require(repository(match.group(1)) == repository(expected_image),
            "runtime imageID repository differs from the requested image")
    return match.group(2)


def ready_container(pod, namespace, expected_image):
    metadata = pod.get("metadata", {})
    require(metadata.get("namespace") == namespace, "pod namespace mismatch")
    require(metadata.get("labels", {}).items() >= SELECTOR.items(), "pod selector mismatch")
    require(not metadata.get("deletionTimestamp"), "pod is terminating")
    owners = [owner for owner in metadata.get("ownerReferences", [])
              if owner.get("controller") is True]
    require(len(owners) == 1 and owners[0].get("kind") == "ReplicaSet",
            "pod is not controller-owned by a ReplicaSet")
    containers = [container for container in pod.get("spec", {}).get("containers", [])
                  if container.get("name") == "ledger-service"]
    require(len(containers) == 1 and containers[0].get("image") == expected_image,
            "pod does not use the requested ledger image")
    conditions = pod.get("status", {}).get("conditions", [])
    require(any(item.get("type") == "Ready" and item.get("status") == "True"
                for item in conditions), "pod is not Ready")
    statuses = pod.get("status", {}).get("containerStatuses", [])
    require(len(statuses) == 1 and statuses[0].get("name") == "ledger-service"
            and statuses[0].get("ready") is True, "ledger container is not Ready")
    container_id = statuses[0].get("containerID")
    require(isinstance(container_id, str) and container_id, "ledger container has no runtime identity")
    digest = runtime_digest(statuses[0].get("imageID", ""), expected_image)
    return metadata.get("name"), metadata.get("uid"), container_id, digest


def select(document, namespace, expected_image):
    matches = []
    for pod in document.get("items", []):
        metadata = pod.get("metadata", {})
        if (metadata.get("namespace") == namespace
                and metadata.get("labels", {}).items() >= SELECTOR.items()
                and not metadata.get("deletionTimestamp")):
            conditions = pod.get("status", {}).get("conditions", [])
            if any(item.get("type") == "Ready" and item.get("status") == "True"
                   for item in conditions):
                matches.append(pod)
    require(len(matches) == 1, "expected exactly one non-terminating Ready ledger check pod")
    identity = ready_container(matches[0], namespace, expected_image)
    require(all(isinstance(value, str) and value for value in identity),
            "selected pod has incomplete runtime identity")
    return identity


def verify(document, namespace, pod_name, pod_uid, container_id, image_digest, expected_image):
    identity = ready_container(document, namespace, expected_image)
    require(identity == (pod_name, pod_uid, container_id, image_digest),
            "ledger check pod or container changed during verification")


def main(argv):
    try:
        mode = argv[1]
        if mode == "validate-image" and len(argv) == 3:
            print(requested_digest(argv[2]))
        elif mode == "select" and len(argv) == 4:
            document = json.load(sys.stdin)
            identity = select(document, argv[2], argv[3])
            print("\t".join(identity))
        elif mode == "verify" and len(argv) == 8:
            document = json.load(sys.stdin)
            verify(document, argv[2], argv[3], argv[4], argv[5], argv[6], argv[7])
        else:
            raise Rejected("invalid invocation")
    except (Rejected, KeyError, TypeError, ValueError, json.JSONDecodeError) as error:
        print(f"DR runtime image check failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
