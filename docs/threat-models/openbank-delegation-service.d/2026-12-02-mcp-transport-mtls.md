- **2026-12-02** — mcp-service → delegation-service hop moves to mTLS (ADR-0383 D3). The 8443
  listener now requests a client certificate (verified against the fleet CA). A new guard,
  `McpTransportGuard`, refuses every `@McpTransportOnly` operation (MCP grant resolve, proposal
  create, hosted create, hosted status) with 403 unless the verified certificate carries the pinned
  DNS SAN of mcp-service's dedicated client certificate. This closes the plaintext hop that was
  baselined in the ASVS L3 V9.1 list, and it adds transport identity to the existing bearer and
  service-account checks, so a stolen mcp-service token is no longer enough on its own. The guard
  fails closed: plaintext, no certificate and another SAN are refused and counted by closed reason,
  and enforcement with no pinned identity refuses to boot. It rolls out in two phases: `report`
  (count `would_refuse`, admit) ships first, so a rollout in either order never refuses a live
  customer call. A one-line flip to `enforce` follows once `would_refuse` has been 0 for 24 h
  (runbook `docs/runbooks/mcp-transport-mtls-cutover.md`). Until that flip, the residual risk (plaintext still accepted) is
  unchanged from before this entry; only visibility is added. A certificate is never an authenticated
  principal (`/api/*` stays bearer-only). Other 8443 callers are unchanged: balance-service and
  customer-edge present no certificate, and keycloak's identity chains to the same CA.
