- **2026-12-02 — customer tool-call telemetry facts (ADR-0384 D2).** mcp-service offers one
  `mcp.customer.tool-call.v1` fact per admitted customer-channel tool-call decision to a bounded
  queue. A worker writes to a plain outbox (`mcp_tool_call_outbox`, Flyway V10) and a relay publishes it to `openbank.mcp.customer.tool-calls`.
  *Information disclosure:* the fact has a closed field set (enums, counts, registered tool and
  capability names, allowlisted client id); arguments, response text, IBANs, amounts and free-text
  refusal reasons cannot be represented, and the response contributes only its byte count — a
  sentinel test fails if any response or reason text reaches the payload. The party id is raw on
  this authenticated in-cluster hop only; analytics-sink is the single key holder that replaces it
  with a per-party keyed reference (ADR-0384 D3), so erasure crypto-shreds one party's key.
  The source expires undelivered and DEAD facts after seven days, skipping live dispatch claims.
  *Denial of service:* the request only offers to a bounded queue. Workers write and expire rows
  in limited batches. Full queues, failed writes and expired facts are metered on
  `openbank_mcp_tool_call_fact_dropped_total{reason}`. *Repudiation:* the separate hash-linked audit
  event remains the evidentiary record.
