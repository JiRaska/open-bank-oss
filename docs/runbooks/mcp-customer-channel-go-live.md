# Customer MCP channel — go-live (ADR-0383 / ADR-0384 / ADR-0385)

Delivery evidence is tracked under #16617 (customer journeys), #16614 (hosted clients) and
#16605 (observability). The route prerequisites were tracked under #16847.
Alerts and their responses: [`mcp-customer-channel.md`](mcp-customer-channel.md).
Service runbook: [`svc-mcp.md`](svc-mcp.md).

The shared sandbox declares the [customer route application](../../openbank-infra/gitops/apps/mcp-customer-route.yaml),
the [Gateway listener](../../openbank-infra/gitops/components/envoy-gateway/gateway.yaml)
and the [customer and hosted routes](../../openbank-infra/gitops/components/mcp-customer-route/httproute.yaml).
For the existing shared deployment, verify the synced revision, route conditions and
external checks in step 6. Run the [isolated synthetic journey](mcp-synthetic-sandbox.md#add-and-verify-the-synthetic-journey)
against its own private entry point. Record these results separately from each hosted
assistant's approval and balance check. Use the ordered changes in section 1 when opening
a new environment. The checkboxes below are qualification criteria for the target environment.

## 0. Preconditions — every box, or stop

No step in section 1 starts until all of these are true **on `origin/main`** and, where stated, in
the sandbox. Check each against the code, not against this list.

### Delivery (#16590)

- [ ] D1 customers-realm tenant selected by `iss`, allowlisted clients only, PKCE S256, exact
      redirect URIs — admission tiers per ADR-0385 (#16664, #16672).
- [ ] D2 DPoP-bound access tokens (5 min, `aud` = mcp) and rotating DPoP-bound refresh with reuse
      detection; connected-clients view and revoke in the app.
- [ ] D3 grant validated against customer + client + `cnf.jkt`; reads only under an active
      `MCP_CLIENT` grant (#16800).
- [ ] D4 customer-scoped downstream tokens; no shared `openbank-services` principal on this channel.
- [ ] D5 throttling before policy: edge per-IP + body cap (this route), shared fail-closed replay
      store and budgets (#16791), concurrency caps, load shedding.
- [ ] D6 proposal store + in-app approval with full SCA and dynamic linking, no exemptions, expiry,
      no bulk approval (#16853, #16845, #16864, #16849); the PDP veto on MCP-client tokens for
      `customer.mcp-proposals.*` is on main (#16915).
- [ ] Caller-scoped opaque account handle instead of raw account ids in tool results (#16863).
- [ ] Untrusted free text sanitised in tool results (#16637).
- [ ] Gate `mcp-customer-channel-propose-only` enforced (it is, on main).
- [ ] Threat model `docs/threat-models/openbank-mcp-service.md` section "Customer channel — route
      exposure" has no row marked **OPEN — blocks go-live**.

### Route prerequisites (#16847)

- [ ] Subject-less audit window keyed by IPv6 /64 and IPv4 /32 (#16919).
- [ ] The mTLS edge hop on `main` (#17004): mcp-service `:8443` (TLS 1.3, client auth REQUIRED,
      Certificate `mcp-service-internal-tls`), `MCP_EDGE_GATEWAY_IDENTITY` pinned to the SAN of
      `envoy-gateway/edge-backend-client-tls.yaml`, and `EnvoyProxy/edge spec.backendTLS.clientCertificateRef`
      in `envoy-gateway/gateway.yaml`. Both Certificates `Ready=True` in the cluster.
- [x] Issuance of the pinned SAN constrained: a dedicated namespaced CA, trusted alone on `:8443` (see "Gateway identity CA" below).

### Observability (#16605, ADR-0384) — no route opens until abuse can be seen

- [ ] Connection lifecycle events from delegation-service for `MCP_CLIENT` grants (today they are
      refused at construction: `DelegationEvents.kt`, "MCP_CLIENT grants are dormant").
- [ ] One bounded tool-call event per call from mcp-service, separate from the audit trail.
- [ ] Proposal funnel events and metrics (created / approved / rejected / expired, time to decision).
- [ ] Active-connection and connected-client gauges from a delegation-service projection.
- [ ] Verify the deployed availability and latency SLOs and p95 for each read tool.
- [ ] Verify the proposal-rejection and zero-traffic alerts as well as the DPoP, replay-store
      and client-error alerts against the target deployment.
- [ ] Exercise the per-client kill switch, connection search and revoke from Admin UI.
- [ ] Warehouse silver and gold marts for connections, tool calls and proposals, party pseudonymised.
- [ ] Fraud-service signals for the channel, in shadow.
- [ ] A synthetic customer (ADR-0252) driving the channel appears in every view above.

### Availability

- [ ] `mcp-service` survives losing a pod: >= 2 replicas, a PodDisruptionBudget and a hostname
      spread. Check the deployed workload against the `public-workload-ha` findings in
      `.github/public-workload-ha-baseline.txt` and remove each exception when it is resolved.

## Gateway identity CA — who can mint the pinned client SAN (decided 2026-12-02)

The edge hop is trusted by IDENTITY, not by IP (owner decision 2026-11-21, #16847, #17004): no
`quarkus.http.proxy.*` forwarding and no trusted-proxy list exist, and the edge client-address
header is honoured only from a client certificate whose DNS SAN equals `MCP_EDGE_GATEWAY_IDENTITY`.

Owner decision 2026-12-02: a **dedicated namespaced CA** issues that one certificate, and
mcp-service trusts **only** that CA for client certificates on `:8443`.

- `envoy-gateway/edge-gateway-client-ca.yaml`: namespaced selfSigned `Issuer` → CA `Certificate`
  `edge-gateway-client-ca` (key generated in-cluster, `rotationPolicy: Never`) → namespaced CA
  `Issuer` `edge-gateway-client-ca`. Only Certificates in `envoy-gateway-system` can use it.
  `edge-backend-client-tls` is issued from it, no longer from the `openbank-ca` ClusterIssuer.
- Trust reaches mcp-service as the public `ca.crt` only: ClusterSecretStore
  `edge-gateway-client-trust` (kubernetes provider, usable only from `platform`, reader Role `get`
  on the one leaf Secret) → ExternalSecret `mcp-edge-gateway-client-trust` →
  `QUARKUS_HTTP_SSL_CERTIFICATE_TRUST_STORE_FILES=/mnt/edge-gateway-client-trust/ca.crt`.
  The volume is required, so a pod with no anchor does not start.
- An `openbank-ca` certificate carrying the pinned SAN, minted in any other namespace, now fails the
  TLS handshake on `:8443`. The SAN pin stays as a second check.

**Cut-over (one sync window).** The leaf is re-issued from the new CA when the issuerRef changes,
and mcp-service rolls onto the new trust anchor. Between the two, the edge hop to `:8443` fails
closed (TLS error, 503 at the edge). Check afterwards:
`kubectl -n envoy-gateway-system get certificate edge-gateway-client-ca edge-backend-client-tls`
(both `Ready=True`), `kubectl -n platform get externalsecret mcp-edge-gateway-client-trust`
(`SecretSynced`), then one customer `/customer/mcp` request through the edge.

**Rotation.**
- Leaf: automatic (90 d, renewed 15 d before expiry). The CA is unchanged, so nothing else moves.
- CA renewal (yearly, 30 d before expiry): re-signs the SAME key, so the anchor stays valid. The
  ExternalSecret refreshes hourly and Quarkus re-reads the file every hour.
- CA key rotation (compromise or policy): a deliberate two-step. (1) Add a second CA and switch the
  ExternalSecret to a template that concatenates both certificates into `ca.crt`, so both are
  trusted. (2) Re-issue the leaf from the new CA, verify the hop, then remove the old CA from the
  bundle and delete it. Never delete `edge-gateway-client-ca` in place
  (`Prune=confirm,Delete=confirm`): a new key with an old anchor in mcp-service breaks the hop.

### CA bundle for the BackendTLSPolicy

There is no trust-manager in the cluster and no CA ConfigMap anywhere in gitops; every in-cluster
TLS client here reads `ca.crt` from its cert-manager Secret. `mcp-customer-backend` therefore
names the Secret `mcp-service-internal-tls` (Envoy Gateway accepts `kind: Secret` in
`caCertificateRefs`). Before step 5 confirm the policy reports `Accepted=True` and
`ResolvedRefs=True` (`kubectl -n platform get backendtlspolicy mcp-customer-backend -o yaml`). If
the installed Envoy Gateway rejects the Secret kind, the owner step is a ConfigMap
`openbank-ca-bundle` in `platform` with key `ca.crt` (the public CA certificate only, copied from
that Secret) and the ref switched to `kind: ConfigMap`.

## 1. Go-live steps — one PR each, in order

1. **Certificate and grant.** Add an ArgoCD Application `mcp-customer-route` in
   `openbank-infra/gitops/apps/` pointing at `components/mcp-customer-route`. Its
   `kustomization.yaml` lists only `grants.yaml` (the Certificate and the ReferenceGrant). Wait
   for `mcp-edge-tls` to be `Ready=True`.
2. **Listener.** Add `https-mcp` to `envoy-gateway/gateway.yaml` (hostname `mcp.open-bank.tech`,
   Terminate with `mcp-edge-tls` from namespace `platform`, `allowedRoutes` selecting only
   `kubernetes.io/metadata.name: platform`). A separate sync from step 1: switching a listener in
   the same sync as its grant left langfuse's listener `RefNotPermitted` (2026-10-03).
3. **Edge hop check (no change, verify only).** No forwarding switch exists any more. Confirm the
   rendered NetworkPolicy `mcp-service-ingress-allow-list` admits `envoy-gateway-system` on
   `:8443` only (generated from this route's backendRef: `openbank-infra/scripts/gen-network-policies.py`),
   and that mcp-service logs no `ProxyForwardingGuard` refusal after the #17004 rollout. A rollout
   that never becomes Ready is the guard failing safe.
4. **Channel on.** `MCP_CUSTOMER_ENABLED=true`, `MCP_CUSTOMER_ISSUER`, and the real client
   allowlist (`MCP_CUSTOMER_ALLOWLIST`). Boot refuses a missing issuer or a malformed allowlist.
   Reconcile the running Keycloak customers realm from the generated template first. Before opening
   the route, verify that the registered resource and the deployed allowlist both equal
   `https://mcp.open-bank.tech/customer/mcp`.
5. **Route.** Add `httproute.yaml` to that `kustomization.yaml` (it carries the HTTPRoute, the
   `BackendTLSPolicy` `mcp-customer-backend`, and the edge policies). external-dns publishes
   `mcp.open-bank.tech` once the route is Accepted.
6. **Verify by effect, from outside the cluster** (each must give the stated answer):
   - An unlisted public path and `POST /mcp` (staff root) both return 404. The route manifest
     lists the customer MCP, hosted OAuth and discovery paths.
   - `GET /.well-known/oauth-protected-resource/customer/mcp` -> 200, with the same canonical
     `resource` as the deployed allowlist and Keycloak registration.
   - `POST /customer/mcp` with no token -> 401 with a `DPoP` challenge carrying `resource_metadata`.
   - A body over 64 KiB -> 413 at the edge.
   - 30 requests in one second from one address -> some 429.
   - Envoy reaches mcp-service over mTLS: the route's backend shows healthy and a direct
     plain-HTTP or no-client-cert request to `mcp-service.platform.svc:8443` from another pod fails
     the handshake.
   - A request carrying forged `X-Forwarded-Host`, `X-Forwarded-For` and
     `X-Envoy-External-Address` headers: the audit row's subject-less key and the `htu` check
     behave exactly as without them (the forged values never reach the service).
   - A synthetic customer completes a read and a proposal, and the proposal appears in the app for
     SCA approval; it never executes from the MCP call.
7. **Delete the three `mcp-service` lines** from `.github/public-workload-ha-baseline.txt` once the
   availability box above is ticked.

## Rollback

Fastest first; each is enough on its own.

1. Remove the `https-mcp` listener from `envoy-gateway/gateway.yaml` (the route detaches; DNS
   record is withdrawn by external-dns).
2. Delete the `mcp-customer-route` Application (prune removes route, policies, grant, certificate).
3. `MCP_CUSTOMER_ENABLED=false` on mcp-service: customer tokens are no longer admitted and the
   metadata endpoints answer 404.

Do not disable DPoP replay protection, client-auth on `:8443`, or the forwarding guard to restore service: failing closed
is the control.
