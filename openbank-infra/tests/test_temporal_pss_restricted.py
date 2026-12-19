"""Rendered Temporal workloads must satisfy Kubernetes restricted Pod Security Standards."""

from __future__ import annotations

import hashlib
import subprocess
import tempfile
import time
import unittest
import unittest.mock
from pathlib import Path

import yaml


ROOT = Path(__file__).resolve().parents[2]
TEMPORAL_DIR = ROOT / "openbank-infra/gitops/components/temporal"
HELMRELEASE = TEMPORAL_DIR / "temporal-helmrelease.yaml"


# Chart archive digests, verified on 2026-12-19 against BOTH the sha256 of the real download and the
# `digest:` of the same version in the chart repository's index.yaml. A chart bump must add its
# digest here (take it from index.yaml and check the downloaded archive against it).
CHART_SHA256 = {
    "1.2.0": "c3825bc35d79441309fec6c36f7be449a08d2556de1f7c43d60dd39f482bac4a",
}
# Bounded network behaviour (#19350): `helm template --repo` fetched live with one 120 s attempt, so a
# slow connection reddened the gate and blocked the merge queue. Now: pull the exact version once
# with a short per-attempt timeout and one retry, verify the digest, render the local archive.
PULL_ATTEMPTS = 2
PULL_TIMEOUT = 45
PULL_RETRY_DELAY = 3


class ChartFetchError(Exception):
    """The chart archive could not be fetched or verified. Says nothing about pod security."""


def pull_chart(repo, chart, version, dest, *, runner=subprocess.run, sleep=time.sleep):
    """`helm pull` the exact version into `dest`, retrying once, and return the verified archive path."""
    want = CHART_SHA256.get(version)
    if want is None:
        raise ChartFetchError(f"no pinned sha256 for {chart} {version}: add it to CHART_SHA256")
    last = ""
    for attempt in range(1, PULL_ATTEMPTS + 1):
        try:
            result = runner(["helm", "pull", chart, "--repo", repo, "--version", version,
                             "--destination", str(dest)], capture_output=True, text=True,
                            timeout=PULL_TIMEOUT, check=False)
            last = result.stderr.strip() if result.returncode else ""
            failed = bool(result.returncode)
        except subprocess.TimeoutExpired:
            last, failed = f"no answer within {PULL_TIMEOUT}s", True
        if not failed:
            archive = Path(dest) / f"{chart}-{version}.tgz"
            if not archive.is_file():
                last, failed = f"{archive.name} was not written", True
            else:
                got = hashlib.sha256(archive.read_bytes()).hexdigest()
                if got != want:
                    raise ChartFetchError(f"{archive.name} sha256 {got} != pinned {want}: "
                                          f"the archive is not the verified chart")
                return archive
        if attempt < PULL_ATTEMPTS:
            sleep(PULL_RETRY_DELAY)
    raise ChartFetchError(f"COULD NOT FETCH chart {chart} {version} from {repo} after "
                          f"{PULL_ATTEMPTS} attempts ({last[:300]}); nothing was rendered, so this "
                          f"is a network failure, not a pod-security finding")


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


class ChartPullTest(unittest.TestCase):
    """The fetch path: red with its own message on persistent failure, green after one retry."""

    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.payload = b"fake chart"
        self.sha = hashlib.sha256(self.payload).hexdigest()
        patch = unittest.mock.patch.dict(CHART_SHA256, {"9.9.9": self.sha})
        patch.start()
        self.addCleanup(patch.stop)

    def runner(self, outcomes):
        queue, calls = list(outcomes), []

        def fake(cmd, **kwargs):
            calls.append(kwargs.get("timeout"))
            outcome = queue.pop(0) if len(queue) > 1 else queue[0]
            if isinstance(outcome, Exception):
                raise outcome
            if outcome == 0:
                (Path(self.tmp.name) / "temporal-9.9.9.tgz").write_bytes(self.payload)
            return subprocess.CompletedProcess(cmd, outcome, "", "" if outcome == 0 else "EOF")

        return fake, calls

    def pull(self, runner):
        return pull_chart("https://example.invalid", "temporal", "9.9.9", self.tmp.name,
                          runner=runner, sleep=lambda _s: None)

    def test_persistent_failure_is_red_and_says_could_not_fetch(self) -> None:
        for outcome in (1, subprocess.TimeoutExpired("helm", PULL_TIMEOUT)):
            fake, calls = self.runner([outcome])
            with self.assertRaisesRegex(ChartFetchError, "COULD NOT FETCH.*not a pod-security finding"):
                self.pull(fake)
            self.assertEqual(calls, [PULL_TIMEOUT] * PULL_ATTEMPTS)

    def test_one_failure_then_success_passes(self) -> None:
        fake, calls = self.runner([1, 0])
        self.assertTrue(self.pull(fake).is_file())
        self.assertEqual(len(calls), 2)

    def test_wrong_digest_is_rejected_and_not_retried_into_a_pass(self) -> None:
        fake, _ = self.runner([0])
        self.payload = b"tampered"
        with self.assertRaisesRegex(ChartFetchError, "not the verified chart"):
            self.pull(fake)

    def test_unpinned_version_is_refused(self) -> None:
        with self.assertRaisesRegex(ChartFetchError, "no pinned sha256"):
            pull_chart("https://example.invalid", "temporal", "0.0.1", self.tmp.name)


class RestrictedViolationTest(unittest.TestCase):
    def test_a_non_restricted_workload_still_fails(self) -> None:
        bad = {"containers": [{"name": "c", "securityContext": {"privileged": True}}]}
        failures = restricted_violations("w", bad)
        self.assertTrue(any("privileged" in f for f in failures), failures)
        self.assertTrue(any("runAsNonRoot" in f for f in failures), failures)

    def test_a_restricted_workload_passes(self) -> None:
        good = {
            "securityContext": {"runAsNonRoot": True, "seccompProfile": {"type": "RuntimeDefault"}},
            "containers": [{"name": "c", "securityContext": {
                "allowPrivilegeEscalation": False, "capabilities": {"drop": ["ALL"]}}}],
        }
        self.assertEqual(restricted_violations("w", good), [])


class TemporalRestrictedRenderTest(unittest.TestCase):
    def test_exact_chart_with_production_values_is_restricted(self) -> None:
        application = documents(HELMRELEASE)[0]
        source = application["spec"]["source"]
        self.assertEqual(source["chart"], "temporal")
        self.assertEqual(source["targetRevision"], "1.2.0")
        self.assertEqual(application["spec"]["destination"]["namespace"], "temporal")

        with tempfile.TemporaryDirectory() as tmp:
            try:
                archive = pull_chart(source["repoURL"], source["chart"], source["targetRevision"], tmp)
            except ChartFetchError as error:
                self.fail(f"could not fetch: {error}")
            result = subprocess.run(
                ["helm", "template", "temporal", str(archive), "--namespace", "temporal",
                 "--values", "-"],
                input=source["helm"]["values"],
                text=True,
                capture_output=True,
                timeout=60,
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
