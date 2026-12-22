# Threat Model — Pyrra SLO controller and API (`openbank-pyrra`)

**Component:** in-cluster SLO controller and error-budget UI; our own digest-pinned, scanned and
signed rebuild of upstream Pyrra v0.10.2 (`openbank-infra/docker/pyrra`).
**Manifests:** `openbank-infra/gitops/components/pyrra/deployments.yaml` (workloads),
`openbank-infra/gitops/components/observability/pyrra.yaml` (services and RBAC), `pyrra-crd.yaml`,
`pyrra-slo-money-path.yaml`, `httproute-tools-gate.yaml`, `networkpolicy-tools-gate.yaml`,
and the rollback Ingress in `openbank-infra/gitops/components/admin-ui/tools-gate.yaml`
**ADRs:** ADR-0088 (SLO-as-code), ADR-0030 (threat-model discipline), ADR-0234 (identity-aware tools gate)
**Review cadence:** on any change to the ClusterRole, the Prometheus query path, or a Pyrra
major/minor upgrade.

Not a money-path service. It is modelled because `pyrra-kubernetes` holds a ClusterRole that can
create, patch and delete `PrometheusRule` objects, and those rules drive money-path burn-rate alerts.

---

## 1. Scope

**In scope.** The `pyrra-kubernetes` and `pyrra-api` Deployments, the ClusterRole that reconciles
`ServiceLevelObjective` objects into Prometheus rules, and the Prometheus queries the API issues.

**Out of scope.** Prometheus itself, Alertmanager routing, and the SLO definitions owned by each
service.

## 2. Data flow

```
 ServiceLevelObjective CRs ──▶ pyrra-kubernetes ──(TB-1: ClusterRole)──▶ PrometheusRule
                                                                      │
 admin tools gate / port-forward ──(TB-2: identity-aware console route)──▶ pyrra-api ─┴─▶ Prometheus query API
```

- **TB-1** — the controller ServiceAccount is bound to ClusterRole `pyrra-kubernetes`. It may
  write Prometheus rules and SLO status. It has no Secret read grant in that role.
- **TB-2** — `pyrra.yaml` defines no Ingress of its own. The console is published on the
  identity-aware admin tools route `/tools/pyrra`, with a rollback Ingress kept for the
  Gateway cutover. A NetworkPolicy limits which sources may reach `pyrra-api`.

## 3. Assets

| Asset | Where | Why it matters |
|---|---|---|
| PrometheusRule objects | cluster, written by the controller | a forged rule silences or fires money-path burn alerts |
| ServiceLevelObjective status | CRD status subresource | operators trust the reported budget |
| Prometheus query results | `pyrra-api` responses | error-budget numbers used for operational decisions |

## 4. STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| **Spoofing** | A pod other than the controller writes SLO status | Only `pyrra-kubernetes` is bound to the ClusterRole | Any compromise of that ServiceAccount inherits the role |
| **Tampering** | A modified image rewrites Prometheus rules | Image built in CI, digest-pinned, scanned, cosign-signed | Upstream Pyrra supply chain, tracked by the scan gate |
| **Repudiation** | A rule change cannot be attributed | Kubernetes audit of the controller ServiceAccount | Rule history is not stored inside Pyrra |
| **Information disclosure** | Error-budget data leaves the cluster | `pyrra.yaml` defines no Ingress. The console is published only on the identity-aware admin tools route, and a NetworkPolicy limits who may reach `pyrra-api` | A caller who passes that gate, or who can reach the API Service from an allowed source, can read the budgets |
| **Denial of service** | Controller stops reconciling SLOs | Single-replica Deployments; the manifests define no readiness, liveness, or startup probe; rules already written remain | A stopped controller leaves stale rules until it returns |
| **Elevation of privilege** | The ClusterRole is wider than reconciliation needs | Role is limited to PrometheusRule and ServiceLevelObjective verbs listed in the manifest | The role is cluster-scoped, so a stolen token is not namespace-bound |

## 5. Verification

- Image: `platform-images.yml` rebuild, scan, sign and attest on changes under `openbank-infra/docker/pyrra`.
- The reviewed workload definitions and seed digest live in `pyrra/deployments.yaml`.
  After ownership transfer, ADR-0358 governs signed deployment pins and digest promotion.
- Independent Trivy of `sha256:d1f5468b2f8e28a573b790a1eee3520a6b16f5c47a1bccf10e070efdba9de8b9` reported Critical 0.
- RBAC: the ClusterRole in `pyrra.yaml` is the privilege surface; widening it is a review trigger for this document.
