# Threat Model — Apicurio Registry (`openbank-apicurio`)

**Component:** in-cluster schema registry for Kafka consumers; our own digest-pinned, scanned and
signed rebuild of upstream Apicurio Registry 3.4.1 with SQL storage (`openbank-infra/docker/apicurio`).
**Manifests:** `openbank-infra/gitops/components/apicurio/` (`registry.yaml`, `postgres.yaml`,
`registry-database.yaml`, `network-policies.yaml`) and `apicurio-runtime/deployments.yaml`
**ADRs:** ADR-0030 (threat-model discipline), ADR-0048 (API contract versioning is separate from
this registry)
**Review cadence:** on any change to authentication, anonymous-read, the ingress allow-list, or an
Apicurio major/minor upgrade.

Not a money-path service. It is modelled because schema writes change what every consumer will
accept, and anonymous read is deliberately left open for in-cluster consumers.

---

## 1. Scope

**In scope.** The registry Deployment, its CNPG database `apicurio-db`, the Keycloak OIDC login,
anonymous read, and the schemas stored in Postgres.

**Out of scope.** Producer and consumer application logic, Kafka itself, and Keycloak.

## 2. Data flow

```
 analytics / admin-ui / messaging pods ──(TB-1: NetworkPolicy, TCP/8080)──▶ apicurio-registry
                                                                              │
                                                                              ├─▶ apicurio-db (CNPG)
                                                                              └─▶ Keycloak (OIDC, writes)
```

- **TB-1** — `apicurio-registry-ingress-allow-list` admits the messaging namespace, `analytics`
  and `admin-ui` on 8080. There is no public Ingress or HTTPRoute for this registry.
- Authentication: `QUARKUS_OIDC_TENANT_ENABLED=true` with the public PKCE client `apicurio-registry`.
  `APICURIO_AUTH_ANONYMOUS_READ_ACCESS_ENABLED=true`, so reads do not need a token.

## 3. Assets

| Asset | Where | Why it matters |
|---|---|---|
| Event schemas | `apicurio-db` | a poisoned schema breaks or widens consumer parsing |
| Database credentials | Secret `apicurio-db-app` | full read/write of the registry store |
| OIDC session for writes | Keycloak realm `openbank` | who may publish a schema |

## 4. STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| **Spoofing** | An unauthenticated caller publishes a schema | Writes require Keycloak OIDC; the client is public+PKCE | Anonymous read remains enabled, so schema contents are visible to any allowed namespace |
| **Tampering** | A modified image serves or stores altered schemas | Image built in CI, digest-pinned, scanned, cosign-signed | Upstream Apicurio supply chain, tracked by the scan gate |
| **Tampering** | Direct SQL write bypassing registry checks | Database credentials exist only in the registry pod secret | A messaging-namespace compromise that can read the secret can rewrite schemas |
| **Repudiation** | A writer denies publishing a schema | Registry versions artifacts in Postgres; writes go through Keycloak identity | Anonymous readers leave no registry identity |
| **Information disclosure** | Schema contents leak outside the cluster | No public route; ingress allow-list | Allowed namespaces can read schemas without a token |
| **Denial of service** | Registry unavailable, consumers cannot fetch schemas | Readiness and liveness probes on `/health/ready` and `/health/live`; CNPG backs the store | Single replica: a crash interrupts schema fetch until restart |
| **Elevation of privilege** | Container escape | `allowPrivilegeEscalation: false`, capabilities dropped | The rebuilt image still runs the upstream process model |

## 5. Verification

- Image: `platform-images.yml` rebuild, scan, sign and attest on changes under `openbank-infra/docker/apicurio`.
- Deployed digest is the GitOps pin in `apicurio-runtime/deployments.yaml`.
- Network: the generated ingress allow-list is the reachability surface; a change to it is a review trigger for this document.
