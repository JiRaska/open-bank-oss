- **2026-12-02 (ADR-0383 D5, #16847; closes the C-S4 go-live blocker)** — Dedicated CA for the edge gateway's client identity. Gitops only.
  - *Spoofing.* The `MCP_EDGE_GATEWAY_IDENTITY` SAN used to come from the `openbank-ca` ClusterIssuer,
    so any namespace able to create a `Certificate` could mint it. It is now issued by a namespaced
    CA `Issuer` in `envoy-gateway-system` (selfSigned bootstrap, key generated in-cluster, nothing in
    git or OpenBao). `QUARKUS_HTTP_SSL_CERTIFICATE_TRUST_STORE_FILES` on `:8443` names ONLY that CA's
    certificate, so an `openbank-ca` certificate carrying the same SAN fails the handshake. The SAN
    pin stays as a second check.
  - *Trust distribution.* Only the public `ca.crt` crosses namespaces: an ESO kubernetes-provider
    ClusterSecretStore, usable only from `platform`, whose reader Role may `get` exactly the
    gateway's leaf Secret (never the CA Secret). The trust volume is required, so a pod without the
    anchor does not start.
  - *Rotation.* The leaf renews automatically under the same CA. The CA renews on the same key
    (`rotationPolicy: Never`). Key rotation is a two-step bundle overlap, documented in the go-live runbook.
  - **Residual:** anyone who may create Certificates or read Secrets in `envoy-gateway-system`
    (cluster admins, ArgoCD, cert-manager, the ESO controller) can still obtain the identity.
    Cut-over is one sync window in which the edge hop fails closed.
  - Rollback: revert the commit. The leaf re-issues from `openbank-ca` and the trust store returns to
    `mcp-service-internal-tls/ca.crt`.
