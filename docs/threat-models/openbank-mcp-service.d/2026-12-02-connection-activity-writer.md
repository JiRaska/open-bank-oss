- **2026-12-02 — Connection activity side path (#16650).** After every customer-channel `tools/call`
  mcp-service offers {party, client, connection or grant, registered tool, capability, outcome, time}
  to a bounded in-memory queue (`ConnectionActivityRecorder`) and a daemon thread posts batches to
  delegation-service on mcp-service's own `m2m` identity. **DoS / availability:** the offer never
  blocks and never throws; a full queue drops and counts (`openbank_mcp_customer_connection_activity_total
  {result="dropped"}`), a failed POST counts `failed` and drops the batch — a down or slow
  delegation-service cannot slow or fail a tool call (proven by `ConnectionActivityRecorderTest`).
  **Information disclosure:** no arguments, results, IBANs or key thumbprints leave the process;
  unregistered tool names and synthetic traffic are never recorded; metric tags carry no party,
  client, connection or key. **Repudiation:** this is customer-facing telemetry and is lossy by
  design; the durable record of each call remains the audit trail.
