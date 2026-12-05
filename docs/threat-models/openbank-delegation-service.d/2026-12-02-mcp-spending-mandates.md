- **2026-12-02 — ADR-0400 customer spending mandates on MCP grants.** New asset: the customer's
  per-grant mandate (`mcp_spending_mandates`, listed payees in `mcp_spending_mandate_payees`).
  *Elevation (injected model proposes past what the customer allowed):* the BINDING check is at
  approval, under a `FOR UPDATE` grant lock, re-evaluating the full mandate (payee policy included;
  KNOWN payees re-read, so a payee no longer trusted is refused) against APPROVED and EXECUTED
  proposals decided in the rolling period ending then; create runs the same rule as an advisory
  precheck. A lowered mandate binds every unapproved proposal; two approvals cannot jointly pass the
  total. Errors refuse; nothing admits: an unreadable trusted-payee set answers a stable
  `503 MANDATE_CHECK_UNAVAILABLE` at create and approval (no proposal written, none approved), and at
  mandate edit it forces SCA. The mandate never outlives its grant, and **part of that control lives
  outside Kotlin**: the V54 trigger `trg_mcp_spending_mandate_clamp_to_grant` on `delegation_grants`
  clamps the mandate expiry when `valid_to` shortens, in the same transaction, for every writer,
  and writes the `McpSpendingMandateChanged` outbox row itself (reason `GRANT_EXPIRY_CLAMP`), so the
  audit trail sees that change too.
  Reviewers of grant-lifecycle changes must read it; `PaymentProposalApiIT` asserts it exists and
  is enabled. The Kotlin check additionally uses the earlier of the two dates.
  *Tampering (assistant or edge widens the mandate):* creating the first mandate, every removal and
  every change that is not a provable narrowing on every dimension (payee rules as sets; any period
  change counts as widening) require an SCA challenge this service consumes with reference
  `mcp-mandate:` + the canonical hash of the new mandate. The routes accept only the verified customer edge (OPA
  `mcp-connect-customer-edge`; mcp-service is denied by test). *Information disclosure:* a refusal
  carries a closed reason code only — no limit, headroom, total or payee — and the change event
  carries no IBANs or amounts. Residual: `openbank.delegation.mcp-mandate.required` defaults to
  `false` until the app sets a mandate at connect (ADR-0400 D6).
