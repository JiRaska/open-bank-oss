- **2026-12-02: hash-linked audit of payment-proposal state changes (ADR-0323, ADR-0401 D5).**
  delegation-service now writes a producer-side hash-linked audit record for every proposal
  state change, including the bulk rejection when a grant is revoked, in the same transaction
  as the change (Flyway V53). It goes through one repository choke point, guarded by a
  structural test. The record carries the real actor, and a system rejection has its own
  operation name. Each link is a row of the existing lifecycle outbox, so there is no second
  dispatcher and no outbox cutover. Links go to `openbank.delegation.audit-chain` under a new Write
  ACL, sent byte-identical so the hash still verifies. If the audit row is not written, the whole transaction fails.
  - *Repudiation:* a committed decision always has a chain position. Deleting, reordering or
    editing a record breaks `AuditChain.verify`, and that position is what an ADR-0401 receipt
    will sign.
  - *Information disclosure:* the record carries the instruction hash, never the payee, IBAN,
    amount or reference, and a test asserts their absence.
  - *Denial of service:* the per-producer head lock serialises decision commits. Decisions are
    human-paced, and the lock is taken last in the transaction.
