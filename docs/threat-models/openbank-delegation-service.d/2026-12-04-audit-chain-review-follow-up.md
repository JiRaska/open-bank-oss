- **2026-12-04: hash-linked proposal audit, review follow-up (#18009).** Each audit record's
  `occurredAt` is now the time of its own transition. Only an approval or rejection carries the
  decision time; an execution outcome no longer inherits the approval time. An ingest-lag alert
  compares the producer's chain head with what audit-service stored.
  - *Information disclosure, accepted:* `payloadSha256` is an unkeyed SHA-256 of the canonical
    instruction, so anyone who can guess the instruction (payee, amount, reference) can confirm a
    guess against it. Its readers are delegation-service, audit-service and the staff authorised
    to read the audit trail, who already have higher access to the proposal itself. The same hash
    is in the customer's own signed receipt by design (ADR-0401 D1), so the audit record adds no
    new exposure.
