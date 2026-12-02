- **2026-12-02** — **Shadow fraud evidence at MCP proposal approval, and anomaly auto-pause (flag off)**
  (ADR-0384 D5, #16605 section 5). New outbound call: approving an MCP proposal calls fraud-service
  `POST /api/v1/fraud/score/mcp-proposal` (action `fraud.score`, shared M2M client, already the
  identity `fraud_rest_ext.rego` admits — no policy change). It sends the creditor IBAN over the
  service hop (fraud-service keys it; it is not logged here: `toString` redacts it).
  **Denial of service:** the call runs before the row lock, outside the transaction, bounded by
  `openbank.delegation.payment-proposals.fraud.timeout` (default 0.8 s, refused above 2 s at boot),
  and every failure — timeout, error status, `Error`, unreadable or `UNKNOWN` answer, even a failure
  assembling the request — becomes recorded `VERDICT_UNAVAILABLE` evidence. Mode `SHADOW` (default)
  never blocks on any verdict; `ENFORCE` is refused at boot until CHALLENGE friction, the REVIEW hold
  and a fail-closed unavailable decision exist. **Repudiation:** the evidence (status, mode, verdict,
  model version, bounded reason codes or unavailable cause) is written once, with the APPROVED
  transition, on the proposal row (V52, CHECK-constrained shape) and on `PaymentProposalApproved`
  (additive optional fields). **Elevation / tampering:** anomaly auto-pause
  (`openbank.delegation.mcp-anomaly-pause.enabled`, default false) reuses the existing SUSPENDED state
  through the ordinary suspend use case (reason `mcp-anomaly-auto-pause:<PATTERNS>`, outbox
  `DelegationSuspended`); off, it only counts `would_pause`. It can only reduce access. Customer
  self-resume with SCA is not built, so the flag must stay off until it is. Rollback: revert; V52
  columns are nullable and unread by older code.
