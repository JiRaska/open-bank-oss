# Threat model: shared Kubernetes tool image (`openbank-sandbox-alpine-k8s`)

Status: Draft. Maintainer security review required.

Owner: Platform engineering. Method: STRIDE. Related: ADR-0030.

## Scope

An image with `kubectl` and shell tools. Platform jobs run scripts in it that are mounted from ConfigMaps: the cost and tier collectors, the vulnerability and image drift scanners, the Argo CD sync check, the nightly scale-down and scale-up, the Keycloak realm checks, the volume attachment reaper, the status export and the alert digest. `alertmanager-read-proxy` runs it as a Deployment.

The logic of each script belongs to its own component. This model covers what they share: the image.

## Trust boundaries

- Most jobs have their own service account. Two pairs share one: the two cost collectors use `cost-collector`, and scale-down and scale-up use `finops-scaledown`. The image has no rights of its own.
- Some jobs receive a secret, for example the ClickHouse password or the Keycloak administrator credentials.

## Assets

| Asset | Why it matters |
|---|---|
| Service account tokens | The scale-down job and the reaper can change workloads or attachments |
| `keycloak-bootstrap` | Administrator access to the identity provider |
| Scan and sync results | A false clean result hides a real problem |

## STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| Spoofing | Another image runs in place of this one | Manifests pin the digest | None known |
| Tampering | A modified tool misuses a token or falsifies a result | The manifests pin a digest | The image was rebuilt outside `platform-images.yml`. The registry holds signature and attestation entries for it, which have not been verified. Issue #20349 moves the build into the reviewed workflow. |
| Repudiation | A change made by a job cannot be traced | API server requests carry the job's service account | Jobs that share an account cannot be told apart by it; depends on audit log retention |
| Information disclosure | A tool leaks a mounted secret | Secrets are given only to the jobs that need them | One bad image reaches all those jobs |
| Denial of service | The image cannot be pulled and jobs stop | The registry is in the same account; alerts watch for stale jobs | All these jobs fail together |
| Elevation of privilege | Container escape | Non-root, all capabilities dropped; main containers use a read-only root filesystem | Some init containers have a writable filesystem |

## Review triggers

A new job that uses this image with a secret or a write permission, or a change to the image build.
