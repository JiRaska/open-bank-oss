- **2026-12-02 — ADR-0400 spending-mandate refusals.** `propose_payment` now distinguishes a
  refusal by the customer's spending mandate (`422 PROPOSAL_MANDATE_REFUSED`) from the other store
  refusals. *Information disclosure:* the model receives one fixed sentence per closed reason code;
  a `reason` outside the vocabulary is dropped by `RestPaymentProposalStore`, so store prose, limits,
  totals and payees never reach the model. *Elevation:* the mandate is enforced in
  delegation-service, not here — mcp-service only relays the outcome, so a compromised tool layer
  cannot raise it. The cached grant is kept on a mandate refusal (the grant is still valid). A
  `503 MANDATE_CHECK_UNAVAILABLE` (the store could not evaluate the mandate and created nothing) gets
  its own fixed sentence; every other 5xx stays a transport failure.
