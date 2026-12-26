# Threat model: shared Python image (`openbank-sandbox-python`)

Status: Draft. Maintainer security review required.

Owner: Platform engineering. Method: STRIDE. Related: ADR-0030.

## Scope

A Python runtime in which platform workloads run scripts mounted from ConfigMaps: `deploy-event-puller` and `gate-health-puller` in `analytics`, `langfuse-exporter` in `ai-platform`, and `holmes-rca` in `observability`.

The logic of each script belongs to its own component. This model covers the shared image.

## Trust boundaries

- The pullers call the GitHub or Kubernetes API and write to ClickHouse.
- `holmes-rca` posts to a chat webhook. `langfuse-exporter` reads from Langfuse.

## Assets

| Asset | Why it matters |
|---|---|
| ClickHouse password | Write access to analytics data |
| GitHub token of `gate-health-puller` | Access to repository data |
| Chat webhook and Langfuse secrets | Posting messages; reading trace statistics |

## STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| Spoofing | Another image runs in place of this one | Manifests pin the digest | None known |
| Tampering | A modified interpreter alters data or uses a secret | The manifests pin a digest | The image was rebuilt outside `platform-images.yml`. The registry holds signature and attestation entries for it, which have not been verified. Issue #20349 moves the build into the reviewed workflow. |
| Repudiation | A written row cannot be traced to a job | Job logs | Several jobs share one ClickHouse account |
| Information disclosure | The runtime leaks a secret | Each workload gets only the secrets it uses | One bad image reaches all of them |
| Denial of service | The image cannot be pulled and data goes stale | Alerts watch for stale jobs | The workloads fail together |
| Elevation of privilege | Container escape | Non-root, all capabilities dropped, read-only root filesystem | None known |

## Review triggers

A new workload that uses this image with a secret, or a change to the image build.
