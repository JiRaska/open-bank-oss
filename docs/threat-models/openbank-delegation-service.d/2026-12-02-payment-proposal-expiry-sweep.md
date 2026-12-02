- **2026-12-02** — Payment-proposal expiry sweep (ADR-0383 D6). A scheduled job now persists
  PENDING → EXPIRED for proposals past `expires_at`, with `PaymentProposalExpired` in the same
  transaction, through the aggregate's `expire` and the existing revision compare-and-set. Before
  it, an unread proposal stayed PENDING in storage (it was refused on read, so never approvable),
  and its expiry was never announced. No new trust boundary, input or principal: the job takes no
  external input, writes only rows already past expiry, and the V38 trigger still forbids any
  transition but PENDING → EXPIRED for them. Concurrency: party advisory lock TRIED (same key as
  create), rows `FOR UPDATE SKIP LOCKED`, so an approval racing the sweep either wins the row
  (and is refused as expired by the aggregate) or finds it EXPIRED. Each row is expired in its own
  transaction, so a row that cannot be expired rolls back alone and is parked (per pod, capped,
  one-hour TTL); a parked row is visible as a gauge with an alert rather than silently retried. Logs
  carry counts, proposal ids and exception class names only.
