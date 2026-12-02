- **2026-12-02: hash-linked audit of payment-proposal decisions (ADR-0323, ADR-0401 D5).**
  delegation-service now writes a producer-side hash-linked audit record for every proposal
  decision, in the same transaction as the decision (Flyway V51), and relays it in chain order to
  `openbank.agent.audit.events` under a new Write ACL.
  - *Repudiation:* a committed decision always has a chain position. Deleting, reordering or
    editing a record breaks `AuditChain.verify`, and that position is what an ADR-0401 receipt
    will sign.
  - *Information disclosure:* the record carries the instruction hash, never the payee, IBAN,
    amount or reference, and a test asserts their absence.
  - *Denial of service:* the per-producer head lock serialises decision commits. Decisions are
    human-paced, and the lock is taken last in the transaction.
