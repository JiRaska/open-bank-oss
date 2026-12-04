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
  transition, on the proposal row (V56, CHECK-constrained shape) and on `PaymentProposalApproved`
  (additive optional fields). **Elevation / tampering:** anomaly auto-pause
  (`openbank.delegation.mcp-anomaly-pause.mode`, default SHADOW (never pauses)) sets the connection's ACTIVE
  MCP grants to SUSPENDED with reason `mcp-anomaly-auto-pause:<PATTERNS>` in native SQL (the PARTY
  suspend path refuses MCP grants by design); SHADOW only counts `would_pause`, and no fraud-service output (verdict or
  reason code) is a pause input — every signal is measured from delegation's own rows (1 h per-grant count; 24 h key churn;
  new payees = last-24 h proposals, newest 200 at most, to a creditor never proposed to before the
  window, history exact at any age by index lookup); a grant without a connection is never paused
  (unresumable) and is recorded as `skipped_no_connection`, not `would_pause`, in SHADOW too —
  the shadow baseline for "patterns that fired" is `would_pause + skipped_no_connection`. The read
  indexes ship in V59 (plain build, out-of-band CONCURRENTLY recipe and `indisvalid` check in its
  header). It can only reduce
  access. **Spoofing / elevation on resume:** new edge-only action
  `delegation.mcp-connect.customer.resume` (rego refuses every other machine). Resume needs an
  `MCP_CLIENT_RESUME` SCA challenge of this party, dynamic-linked by sca-service to
  `mcp-resume:<connection>` and a hash over each paused grant's id, lifecycle revision and reason,
  then a compare-and-set on those revisions — so an approval cannot release another connection, a
  later re-pause, or any operator/kill-switch suspension (other reasons never match). No MCP
  lifecycle event yet (#17995 brings the topic). The flag stays off until resume and customer
  notification are live. Rollback: revert; V56 columns are nullable and unread by older code.
