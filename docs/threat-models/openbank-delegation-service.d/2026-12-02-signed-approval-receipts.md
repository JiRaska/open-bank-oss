- **2026-12-02: signed approval receipts (ADR-0401 D1 to D4).** An approval enqueues a `PENDING`
  receipt in its own transaction (Flyway V62). A scheduled signer, leasing rows of that table (no outbox
  table), signs it after commit with ES256 over a
  domain-separated JCS body that binds the instruction hash and the approval's audit-chain
  position.
  - *Repudiation:* the bank's statement of what it approved is verifiable offline with the
    published key.
  - *Spoofing and tampering:* the domain prefix stops a signature being reused as any other
    statement, and changing any field breaks verification. Tests cover both.
  - *Denial of service:* signing never blocks or rolls back an approval. Retries are per row with
    backoff, so one bad row cannot stall the rest, and backlog and stuck alerts make the lag
    visible.
  - *Information disclosure:* the receipt carries no payee, IBAN or amount.
  - *Elevation:* production signs only with a managed, non-exportable key. Without one,
    production leaves receipts `PENDING` and never falls back to a software key.
  - *Repudiation of the evidence itself:* `delegation_approval_receipts` refuses DELETE and
    TRUNCATE by trigger, like the proposals table, so a receipt cannot be removed quietly.
    Receipts exist from the V62 deploy onward; earlier approvals have none. With no managed key
    configured (`signer=none`), approvals still succeed and their receipts wait as
    `signer_unconfigured`.
