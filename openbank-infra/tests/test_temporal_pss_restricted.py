"""Rendered Temporal workloads must satisfy Kubernetes restricted Pod Security Standards."""

from __future__ import annotations

import subprocess
import unittest
from pathlib import Path

import yaml


ROOT = Path(__file__).resolve().parents[2]
TEMPORAL_DIR = ROOT / "openbank-infra/gitops/components/temporal"
HELMRELEASE = TEMPORAL_DIR / "temporal-helmrelease.yaml"


def documents(path: Path) -> list[dict]:
    return [document for document in yaml.safe_load_all(path.read_text()) if document]


def pod_template(resource: dict) -> dict:
    if resource["kind"] == "CronJob":
        return resource["spec"]["jobTemplate"]["spec"]["template"]
    return resource["spec"]["template"]


def restricted_violations(name: str, spec: dict) -> list[str]:
    """Check the restricted controls over a concrete PodSpec (Kubernetes v1.25+)."""
    failures: list[str] = []
    pod_context = spec.get("securityContext") or {}
    pod_seccomp = (pod_context.get("seccompProfile") or {}).get("type")

    if pod_context.get("runAsNonRoot") is not True:
        failures.append(f"{name}: pod securityContext.runAsNonRoot must be true")
    if pod_seccomp not in {"RuntimeDefault", "Localhost"}:
        failures.append(f"{name}: pod seccompProfile must be RuntimeDefault or Localhost")
    for field in ("hostNetwork", "hostIPC", "hostPID"):
        if spec.get(field) is True:
            failures.append(f"{name}: {field} must not be enabled")

    allowed_volumes = {
        "configMap",
        "csi",
        "downwardAPI",
        "emptyDir",
        "ephemeral",
        "persistentVolumeClaim",
        "projected",
        "secret",
    }
    for volume in spec.get("volumes") or []:
        used_types = set(volume) - {"name"}
        if not used_types or not used_types <= allowed_volumes:
            failures.append(f"{name}: volume {volume.get('name')} uses a restricted type")

    for container in (spec.get("initContainers") or []) + (spec.get("containers") or []):
        container_name = f"{name}/{container.get('name', '<unnamed>')}"
        context = container.get("securityContext") or {}
        if context.get("runAsNonRoot") is False:
            failures.append(f"{container_name}: runAsNonRoot must not override the pod with false")
        if context.get("allowPrivilegeEscalation") is not False:
            failures.append(f"{container_name}: allowPrivilegeEscalation must be false")
        if context.get("privileged") is True:
            failures.append(f"{container_name}: privileged must not be enabled")
        if context.get("procMount", "Default") != "Default":
            failures.append(f"{container_name}: procMount must be Default")
        if context.get("runAsUser") == 0:
            failures.append(f"{container_name}: runAsUser must not be root")

        capabilities = context.get("capabilities") or {}
        if "ALL" not in (capabilities.get("drop") or []):
            failures.append(f"{container_name}: capabilities.drop must include ALL")
        if set(capabilities.get("add") or []) - {"NET_BIND_SERVICE"}:
            failures.append(f"{container_name}: only NET_BIND_SERVICE may be added")

        container_seccomp = (context.get("seccompProfile") or {}).get("type")
        if container_seccomp == "Unconfined":
            failures.append(f"{container_name}: seccompProfile must not be Unconfined")
        if not pod_seccomp and container_seccomp not in {"RuntimeDefault", "Localhost"}:
            failures.append(f"{container_name}: a restricted seccompProfile is required")
        for port in container.get("ports") or []:
            if port.get("hostPort", 0):
                failures.append(f"{container_name}: hostPort must not be set")

    for sysctl in (pod_context.get("sysctls") or []):
        if sysctl.get("name") not in {
            "kernel.shm_rmid_forced",
            "net.ipv4.ip_local_port_range",
            "net.ipv4.ip_unprivileged_port_start",
            "net.ipv4.tcp_syncookies",
            "net.ipv4.ping_group_range",
        }:
            failures.append(f"{name}: unsafe sysctl {sysctl.get('name')}")
    return failures


class TemporalRestrictedRenderTest(unittest.TestCase):
    def test_exact_chart_with_production_values_is_restricted(self) -> None:
        application = documents(HELMRELEASE)[0]
        source = application["spec"]["source"]
        self.assertEqual(source["chart"], "temporal")
        self.assertEqual(source["targetRevision"], "1.2.0")
        self.assertEqual(application["spec"]["destination"]["namespace"], "temporal")

        result = subprocess.run(
            [
                "helm",
                "template",
                "temporal",
                "temporal",
                "--repo",
                source["repoURL"],
                "--version",
                source["targetRevision"],
                "--namespace",
                "temporal",
                "--values",
                "-",
            ],
            input=source["helm"]["values"],
            text=True,
            capture_output=True,
            timeout=120,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        rendered = [document for document in yaml.safe_load_all(result.stdout) if document]
        workloads = [item for item in rendered if item["kind"] in {"Deployment", "Job"}]

        names = {item["metadata"]["name"] for item in workloads}
        self.assertEqual(
            names,
            {
                "temporal-admintools",
                "temporal-frontend",
                "temporal-history",
                "temporal-matching",
                "temporal-worker",
                "temporal-schema-1-2-0-1",
            },
        )
        failures = []
        for workload in workloads:
            failures.extend(
                restricted_violations(
                    workload["metadata"]["name"], pod_template(workload)["spec"]
                )
            )
        self.assertEqual(failures, [], "\n".join(failures))

    def test_local_jobs_and_cnpg_are_restricted(self) -> None:
        failures = []
        for filename in (
            "temporal-namespace-registration.yaml",
            "temporal-namespace-reconcile.yaml",
        ):
            workload = documents(TEMPORAL_DIR / filename)[0]
            failures.extend(
                restricted_violations(
                    workload["metadata"]["name"], pod_template(workload)["spec"]
                )
            )

        cluster = next(item for item in documents(HELMRELEASE) if item["kind"] == "Cluster")
        # CNPG's Cluster.spec.securityContext is a ContainerSecurityContext and
        # podSecurityContext is a PodSecurityContext. Validate the operator inputs
        # together as the concrete restricted contract for its generated Pods.
        cnpg_spec = {
            "securityContext": cluster["spec"].get("podSecurityContext"),
            "containers": [
                {
                    "name": "postgres",
                    "securityContext": cluster["spec"].get("securityContext"),
                }
            ],
        }
        failures.extend(restricted_violations("temporal-db", cnpg_spec))
        self.assertEqual(failures, [], "\n".join(failures))


if __name__ == "__main__":
    unittest.main()
