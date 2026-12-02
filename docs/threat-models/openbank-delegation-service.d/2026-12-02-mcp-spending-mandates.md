- **2026-12-02 — ADR-0400 customer spending mandates on MCP grants.** New asset: the customer's
  per-grant mandate (`mcp_spending_mandates`, listed payees in `mcp_spending_mandate_payees`).
  *Elevation (injected model proposes past what the customer allowed):* the proposal store refuses
  at create inside the per-party and grant locks, and re-checks at approval under a `FOR UPDATE`
  grant lock, so a lowered mandate binds every unapproved proposal and two approvals cannot jointly
  pass the rolling total. Errors refuse; nothing admits. *Tampering (assistant or edge widens the
  mandate):* any widening, and every removal, requires an SCA challenge this service consumes with
  reference `mcp-mandate:` + the canonical hash of the new mandate; narrowing needs only the
  customer session. The routes accept only the verified customer edge (OPA
  `mcp-connect-customer-edge`; mcp-service is denied by test). *Information disclosure:* a refusal
  carries a closed reason code only — no limit, headroom, total or payee — and the change event
  carries no IBANs or amounts. Residual: `openbank.delegation.mcp-mandate.required` defaults to
  `false` until the app sets a mandate at connect (ADR-0400 D6).
