- **2026-12-02** — **Expiry sweep: an MCP grant no longer stops party grants from expiring**
  - *Defect (authorization):* the hourly sweep built `DelegationExpired` for an expiring
    `MCP_CLIENT` grant. That event's dormancy guard throws for a non-PARTY grantee, and the exception
    aborted the batch. Every PARTY grant processed after it stayed `ACTIVE` past `validTo`, so product
    projections kept enforcing delegated access that had ended. The only signal was one ERROR line
    per hour.
  - *Fix:* MCP grants expire with no event on the shared topic. Every grant is expired in isolation,
    with a failure counter, and a run with any failed grant records no liveness success.
  - *Detection:* the gauge `openbank_delegation_expiration_overdue_active_party` counts PARTY grants
    still ACTIVE more than an hour past `validTo`. Owners can run the same count read-only in the
    database to check whether live data was affected.
