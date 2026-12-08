- **2026-12-02** — The Delegation REST client gains configuration for a dedicated client
  certificate on the HTTPS hop (ADR-0383 D3). The first phase provisions the certificate and
  TLS configuration while keeping the existing URL. A separate GitOps change mounts the new
  material and switches the client to HTTPS after verifying Delegation ingress. Enforcement
  follows observed successful traffic. The ASVS V9.1 plaintext baseline entry stays until the
  client switches transports.
