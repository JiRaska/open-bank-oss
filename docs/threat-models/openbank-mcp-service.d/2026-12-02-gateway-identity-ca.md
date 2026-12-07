- **2026-12-02 (ADR-0383 D5, #16847; C-S4 go-live blocker, phase 1)** — Dedicated CA for the edge gateway's client identity. Gitops only.
  - *Spoofing.* The `MCP_EDGE_GATEWAY_IDENTITY` SAN comes from the `openbank-ca` ClusterIssuer, so any
    namespace able to create a `Certificate` can mint it. A namespaced selfSigned → CA `Issuer` now
    exists in `envoy-gateway-system`. Its key is generated in-cluster and is in neither git nor OpenBao.
    Phase 2 (owner-run, go-live runbook) publishes the PUBLIC CA certificate to git and switches the
    leaf and the `:8443` trust store to it. Until then nothing changes on the wire.
  - *Trust distribution without key exposure.* RBAC cannot narrow a grant to `ca.crt`, so no identity
    is given read on the leaf or the CA Secret (both hold a private key). A first draft did grant one
    and was caught in review. Gate `rbac-certificate-keys` (enforced) now fails any gitops Role that
    may read a cert-manager Certificate's Secret, or every Secret in such a namespace. It is proven
    red on that draft.
  - *Rotation.* Leaf automatic under the same CA. A CA renewal reuses the key (`rotationPolicy: Never`)
    but moves notAfter, so the anchor is re-published within the 30-day window. Key rotation overlaps
    both certificates in the published bundle.
  - **Residual:** anyone who may create Certificates or read Secrets in `envoy-gateway-system`
    (cluster admins, ArgoCD, cert-manager) can still obtain the identity.
  - Rollback: revert the commit. Nothing consumes the CA yet.
