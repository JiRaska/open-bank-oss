# MCP transport mTLS cutover (ADR-0383 D3)

The delegation-service transport guard covers MCP grant resolution, activity ingest, proposal
creation and hosted proposal status. The API continues to require the existing bearer identity.

1. **Prepare the listener and credentials.** Before shipping this phase, the owner verifies that the
   actual Keycloak MCP authority client certificate chains to the CA trusted by the Delegation
   HTTPS listener. The listener requests client certificates and checks any chain that a caller
   presents, even while the application guard is in report mode. Ship the Delegation listener in
   `report`, its MCP ingress policy and the MCP client Certificate and TLS ConfigMap. Keep the
   existing MCP client URL and the ASVS plaintext baseline entry.
2. **Switch the MCP client in a separate GitOps change.** Verify that Delegation has rolled in
   report mode, the MCP workload can reach its HTTPS listener and the MCP client Certificate is
   Ready. The client-switch phase mounts the client certificate pair at
   `/mnt/delegation-client-tls`, projects `mcp-delegation-tls` as `application.yaml` beside the
   existing `mcp-bound-read-tls` `application.properties`, points the Delegation REST client at
   HTTPS on port 8443, selects `delegation-mtls` and retires its ASVS plaintext baseline entry.
   After rollout, verify authenticated requests from the new MCP pods and verify existing 8443
   callers, including the Keycloak MCP authority flow. A merged manifest alone is not evidence
   that these runtime checks passed.
3. **Enforce in a separate later change.** After the client switch, observe successful guarded-route traffic and
   the presence of the refusal series for a full 24 hours. Every reason must stay at zero:

   ```promql
   sum by (reason) (increase(openbank_delegation_mcp_transport_refused_total{decision="would_refuse"}[24h]))
   ```

   The metric records application guard decisions. Check listener health and the successful
   end-to-end flows separately. The enforcement change sets
   `OPENBANK_DELEGATION_MCP_TRANSPORT_MODE=enforce`.

Use `reason` to investigate application refusals. `plaintext` identifies traffic on the old
listener. `no_certificate` points to an absent peer certificate. `identity_mismatch` points to a
presented certificate whose DNS SAN differs from the accepted identity.

After enforcement, check `decision="refused"` and continue verifying successful MCP calls.
To roll back the client switch, first confirm the guard is in report mode, then revert the client
GitOps change. To roll back enforcement alone, restore the guard to report mode.
