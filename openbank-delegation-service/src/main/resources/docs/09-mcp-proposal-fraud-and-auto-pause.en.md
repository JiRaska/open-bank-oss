# MCP proposal fraud evidence and anomaly auto-pause

## Fraud evidence at approval (ADR-0384 D5)

When the customer approves an MCP proposal, `PaymentProposalService.approve` asks fraud-service for
a shadow verdict before taking the row lock. `ProposalFraudGate` bounds the call
(`openbank.delegation.payment-proposals.fraud.timeout`, default `PT0.8S`, at most 2 s) and turns
every failure into `VERDICT_UNAVAILABLE` with a cause (`TIMEOUT`, `ERROR`, `MALFORMED_RESPONSE`).

The evidence is stored with the APPROVED transition (columns `fraud_*`, V56) and carried on
`PaymentProposalApproved`. Metric: `openbank_delegation_proposal_fraud_evidence_total{mode,outcome}`.

Mode: `openbank.delegation.payment-proposals.fraud.mode`, default `SHADOW`. In shadow, approval
always proceeds. `ENFORCE` is refused at boot until enforcement exists.

## Anomaly auto-pause

Mode `openbank.delegation.mcp-anomaly-pause.mode`: `OFF` (no evaluation), `SHADOW` (default: record `would_pause`, never pause), `ENFORCE`. After a proposal is created
or approved, `McpAnomalyPauseService` checks high-confidence patterns:

| Pattern | Fires when |
|---|---|
| `NEW_PAYEE_PROPOSAL_BURST` | 3 or more proposals in the last 24 h (the newest 200 at most) to a creditor this party never proposed to before that 24 h window — history checked exactly at any age, by index point lookup — **and** `PROPOSAL_BURST` or `KEY_CHURN` also fired |
| `PROPOSAL_BURST` | 10 or more proposals on one grant in an hour |
| `KEY_CHURN` | 3 or more distinct DPoP keys for one party and client in 24 h |
| `READ_SCRAPING` | reserved for mcp-service per-call events (no producer yet) |

- SHADOW: nothing changes; `openbank_delegation_mcp_anomaly_pause_total{decision="would_pause",pattern}` counts.
- Nothing from fraud-service (verdict or reason codes) is an input: every signal is measured by delegation-service from its own rows.
- A grant without a connection (non-hosted path) is never paused, because the customer could not resume it. In every mode — SHADOW included — it is recorded as `decision="skipped_no_connection"`, **not** `would_pause`, so read the shadow baseline as `would_pause + skipped_no_connection` for "patterns that fired".
- Windows and bounds: proposals on the grant in the last 1 h (index range on `(grant_id, created_at)`); distinct DPoP keys on the party's MCP grants for the client created in the last 24 h (one `COUNT(DISTINCT)` over `idx_delegation_grants_mcp_client_created`); new-payee as in the table. No table scan; indexes in V59 (see its header for the out-of-band `CONCURRENTLY` build and the `pg_index.indisvalid` check).
- Evaluation failures count as `decision="pause_eval_failed"`; a failed pause returns `FAILED`.
- ENFORCE: every ACTIVE grant of the connection is SUSPENDED (`McpGrantPauseStore`) with reason
  `mcp-anomaly-auto-pause:<PATTERNS>`; pending proposals are rejected in the same transaction.
  SUSPENDED refuses reads and proposals. The ordinary suspend path is not used: it refuses
  MCP_CLIENT grants (ADR-0383 D3 dormancy), and the PARTY lifecycle topic must not carry them.
  The MCP lifecycle events (`McpClient*` on `openbank.delegation.mcp-client-events`) arrive with
  #17995; until then no event is emitted for a pause or resume.

## Customer resume with SCA

1. The app reads `GET /mcp/connections/{id}/resume-context` (edge) for `approvalRequestId`
   (`mcp-resume:<connection id>`) and `payloadSha256` (over each paused grant's id, lifecycle
   revision and reason).
2. The app raises an SCA challenge with purpose `MCP_CLIENT_RESUME` carrying those values; the
   device signs them.
3. `POST /mcp/connections/{id}/resume` with the challenge id. delegation-service checks party and
   purpose, sca-service spends the challenge only if the signed values match, and the grants are
   reinstated by compare-and-set on the exact revisions signed (a re-pause in between is a 409).

Only `mcp-anomaly-auto-pause:` suspensions are offered; an operator or kill-switch suspension
reads as 404. The flag stays off until this resume and the customer notification are both live.

## Bank holds win

Who paused a grant is stored apart from the reason (`pause_provenance`). Only `AUTO_ANOMALY` is
customer-resumable. `BANK` is a reserved, guarded state that no writer sets today (operator
revocation moves grants to REVOKED, and the client kill switch does not touch grants, ADR-0384); a
database trigger forbids turning `BANK` back into `AUTO_ANOMALY`. Resume is refused when the
connection is revoked, when the client is suspended by the kill switch (`mcp_client_suspensions`, once #17995 is on main), or any of its grants is suspended without auto-pause provenance, and the
compare-and-set re-checks revocation in the same statement. On the SCA side the device signs the
connection and pause hash and must be at least 72 h enrolled. The challenge is spent before the
compare-and-set, so a state change in between costs the customer one fresh approval.
