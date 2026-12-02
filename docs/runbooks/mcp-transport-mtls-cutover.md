# Runbook — MCP transport mTLS cutover (ADR-0383 D3)

delegation-service serves its MCP-only operations (grant resolve, proposal create, hosted create,
hosted status) only to mcp-service's pinned client certificate (`McpTransportGuard`). The guard
rolls out in two phases, because the customer channel is live and the two services roll
independently.

1. **Report** (shipped first). `OPENBANK_DELEGATION_MCP_TRANSPORT_MODE=report`: every MCP-only
   request is evaluated and admitted, and what enforcement WOULD refuse is counted.
2. **Enforce**: a one-line gitops change sets the same variable to `enforce`. From then on,
   plain HTTP, a missing certificate or another SAN gets 403 `MCP_TRANSPORT_REFUSED`.

Flip to enforce only when all of these hold:

- both delegation-service and mcp-service run the release that carries the guard and the client
  certificate (`kubectl -n platform get certificate mcp-delegation-client-tls` is `Ready`);
- this query has returned 0 for the last 24 hours:

  ```promql
  sum by (reason) (increase(openbank_delegation_mcp_transport_refused_total{decision="would_refuse"}[24h]))
  ```

  The metric is deliberately alert-free; it exists to gate this step.

If the query is non-zero, the reason says why. `plaintext` means a caller still uses 8126 (an
mcp-service pod on the old URL). `no_certificate` means the TLS bucket is not selected
(`MCP_DELEGATION_TLS_CONFIGURATION`). `identity_mismatch` means a different certificate is being
presented: check the Secret mounted at `/mnt/delegation-client-tls`.

After the flip, `decision="refused"` should stay at 0. To back out, set the variable to `report`
again. No rebuild is needed; client auth `request` on 8443 changes nothing for callers that present
no certificate.
