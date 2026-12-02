# MCP channel shadow scoring (ADR-0384 D5)

When a customer approves, in the app, a payment that an MCP client proposed, delegation-service
asks this service for a **shadow** verdict: `POST /api/v1/fraud/score/mcp-proposal`. The verdict is
recorded, measured and returned as evidence. No surface honours it, the customer never sees it, and
it never blocks the approval (owner decision on #16605 section 5; ADR-0139 champion/challenger).

## Signals (typed, data-minimised)

| Signal | Source | Rule / reason code |
|---|---|---|
| Payee never paid from this account | keyed payee history (ADR-0377 D3) | `NEW_PAYEE` (+25); `PAYEE_UNKNOWN` (0) when no key |
| Amount band | request | `AMOUNT_BAND_HIGH` (+20) at 5000 and above |
| Connection age at proposal | grant creation time from delegation | `YOUNG_CONNECTION` (+20) under 1 h |
| Key (jkt) novelty | delegation: thumbprint unseen on this party's earlier MCP grants | `NOVEL_KEY` (+10) |
| Time from proposal to approval | request | `HASTY_APPROVAL` (+10) under 10 s |
| Party proposals in 24 h | this service's own decision table | `PROPOSAL_BURST` (+15) at 5 |
| New-payee proposals in 24 h | same | `NEW_PAYEE_BURST` (+30) at 3 |

Score is capped at 100 and mapped to the existing verdicts: CHALLENGE at 40, REVIEW at 60,
DECLINE at 85. Rules version `mcp-channel-rules-v1`; any weight or threshold change bumps it.

## Storage and outputs

- `mcp_proposal_shadow_verdict` (V14): one immutable row per proposal id. No payee, no amount.
- Metrics: `openbank_fraud_mcp_shadow_verdicts_total{verdict,amount_band,model_version}` and
  `openbank_fraud_mcp_shadow_reasons_total{reason,model_version}`.
- Operator panel (stream G2): `GET /api/v1/fraud/mcp-proposals/shadow-summary?windowHours=24`
  (`fraud.review.read`, staff only) returns counts by verdict, reason and model version. Synthetic
  traffic is excluded.

## Drift and baseline

The thresholds are a first calibration, not a measured baseline. Before any enforcement:

1. Collect at least 30 days of non-synthetic decisions.
2. Compare the verdict distribution per week. If the share of REVIEW or DECLINE moves by more than
   half between weeks without a rules-version change, treat it as drift and investigate before
   tuning anything.
3. Join decisions to confirmed fraud outcomes (ADR-0378 gated learning) to measure precision per
   reason code. A reason code with no confirmed-fraud lift is a candidate for removal.
4. Enforcing is a separate decision: delegation-service refuses `ENFORCE` at boot today.

## Not yet wired

- Per-call anomaly events from mcp-service (stream E) and connection lifecycle events (stream G)
  are not consumed: no producer exists on main. Read-sweep and key-reuse patterns are channel abuse
  analytics (ADR-0384 D3), not fraud inputs.
