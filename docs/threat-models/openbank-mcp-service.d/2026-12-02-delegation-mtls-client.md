- **2026-12-02** — The Delegation REST client gains configuration for a dedicated client
  certificate on the HTTPS hop (ADR-0383 D3). The first phase provisions the certificate and
  TLS configuration while keeping the existing URL. The separate client-switch phase mounts the
  new material, projects the TLS bucket as `application.yaml`, selects `delegation-mtls` and
  switches the client to HTTPS after verifying Delegation ingress. It retires only the
  mcp-service to Delegation ASVS V9.1 plaintext baseline entry. Enforcement remains a later
  change gated by observed successful traffic.
