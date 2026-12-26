# Threat model: Pact Broker (`openbank-pact-broker`)

Status: Draft. Maintainer security review required.

Owner: Platform engineering. Method: STRIDE. Related: ADR-0030.

## Scope

The `pact-broker` Deployment and its database. The broker stores consumer contracts and verification results, which CI reads before a deployment. The CI workflows are out of scope.

Manifests: `openbank-infra/gitops/components/pact-broker/`.

## Trust boundaries

- `pact-broker-ingress-allow-list` admits pods of the same namespace, and `admin-ui`, `ingress-nginx` and `envoy-gateway-system`.
- Basic authentication protects every path except the heartbeat. A read-only account is separate from the writing account.

## Assets

| Asset | Why it matters |
|---|---|
| Contracts and verification results | A false result could let an incompatible service through |
| `pact-broker-basic-auth` | Allows writing contracts and results |
| `pact-broker-db-app` | Direct access to the stored data |

## STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| Spoofing | A caller publishes a false result | Basic authentication for writes | One shared writing account |
| Tampering | A modified image alters results | The manifest pins a digest | The image was rebuilt outside `platform-images.yml`. The registry holds signature and attestation entries for it, which have not been verified. Issue #20349 moves the build into the reviewed workflow. |
| Repudiation | A publisher denies a result | Results carry the version and build that published them | The shared account does not identify a person |
| Information disclosure | Contracts leak | Read access needs an account | Contracts describe APIs and hold no customer data |
| Denial of service | The broker is down and deployment checks fail | Health probes; data is in Postgres | Checks wait until the broker returns |
| Elevation of privilege | Container escape | Non-root, all capabilities dropped | The process model is upstream's |

## Review triggers

A change to authentication, the public route, the allow-list, or the image build.
