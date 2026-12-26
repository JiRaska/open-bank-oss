# Threat model: Langfuse web (`openbank-langfuse`)

Status: Draft. Maintainer security review required.

Owner: Platform engineering. Method: STRIDE. Related: ADR-0030.

## Scope

The `langfuse-web` Deployment in `ai-platform`: the UI and API that store traces of LLM calls. The separate `langfuse-worker` runs its own rebuilt image and holds the same database, ClickHouse and application secrets as the web pod, so a compromised worker exposes the same data. The LiteLLM gateway, ClickHouse and the CNPG operator are out of scope.

Manifests: `langfuse-v3.yaml`, `langfuse-httproute.yaml` and `network-policies.yaml` in `openbank-infra/gitops/components/ai-platform/`.

## Trust boundaries

- `langfuse-web-ingress-allow-list` admits pods of the same namespace, and `admin-ui`, `ingress-nginx` and `envoy-gateway-system` on port 3000.
- The pod reads its Postgres, ClickHouse and application secrets from three Kubernetes Secrets, and uses an S3 bucket for event uploads.

## Assets

| Asset | Why it matters |
|---|---|
| Trace content | Prompts and answers can contain business or personal data |
| `langfuse-secrets` | Session signing, key salt and encryption key |
| Database credentials | Read and write access to all traces |

## STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| Spoofing | A stranger registers an account | Sign-up is disabled | Account security depends on Langfuse login |
| Tampering | A modified image changes or leaks traces | The manifest pins a digest | The image was rebuilt outside `platform-images.yml`. The registry holds signature and attestation entries for it, which have not been verified. Issue #20349 moves the build into the reviewed workflow. |
| Repudiation | A user denies a change | Langfuse records its own users | No independent audit trail |
| Information disclosure | Traces reach an unintended reader | Network allow-list; login; product telemetry off | Every admitted namespace can reach the login page |
| Denial of service | The UI or API stops | Traces are kept in ClickHouse and Postgres | Single replica |
| Elevation of privilege | Container escape | Non-root, all capabilities dropped | The root filesystem is writable |

## Review triggers

A change to the login method, the allow-list, the public route, or the image build.
