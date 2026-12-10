- **2026-12-02** — Delegation adds an mTLS identity guard for MCP-only operations (ADR-0383 D3).
  The HTTPS listener requests a client certificate and verifies any certificate presented against
  the fleet CA. In report mode it records potential refusals while preserving the original MCP
  client route. In enforce mode it requires a verified certificate containing the pinned DNS SAN
  for grant resolve, activity ingest, proposal create, hosted create and hosted proposal status.
  API routes continue to authenticate with the existing bearer and service-account checks.
  **Rollout:** the owner verifies the actual Keycloak authority certificate chain before the
  listener change ships. Balance uses server-only TLS. After the listener and MCP ingress have
  been verified and the new MCP client certificate is ready, the separate client-switch phase
  mounts that identity and switches the MCP client to HTTPS. The guard stays in `report`; a full
  day of successful traffic with no potential refusals gates the later enforcement change
  (runbook `docs/runbooks/mcp-transport-mtls-cutover.md`).
  **Residual:** shared-CA issuance leaves the SAN pin dependent on certificate issuer policy.
  The bearer and service-account checks continue to enforce request identity. A dedicated issuer
  restricted to the MCP client identity remains a follow-up.
