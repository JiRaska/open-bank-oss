- **2026-12-02** — The delegation-service client (grant resolve and proposal store) now uses mTLS
  to delegation's 8443 listener. It presents a dedicated client certificate,
  `mcp-delegation-client-tls`, whose SAN is distinct from this service's own server certificate,
  so the pin on the delegation side names a key that only this Secret holds. Server trust is the
  fleet CA. Before this, the hop was plaintext (ASVS V9.1 baseline entry, now removed).
