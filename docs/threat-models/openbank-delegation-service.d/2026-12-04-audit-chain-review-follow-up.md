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
  - *Personal data in an append-only record, accepted:* for a customer's own approval or
    rejection, `actorId` is the deciding party's id (actorType `HUMAN`). It lands in a hash-linked
    chain that cannot be edited without breaking verification, and in audit-service's append-only
    store. As in audit-service's `06-compliance`, the 10-year AML and EBA ICT retention is a legal
    obligation that overrides erasure under Art. 17, so the party id is not erased from these
    records. It is the only personal identifier in the record: the instruction is bound by hash,
    and the MCP client is a client id, not a person.
  - *Lock order:* a create that expires stale rows and a grant revoke that rejects them used to
    lock the same rows in opposite orders around the chain-head lock, which could deadlock (40P01)
    and make the revoke the victim. Both now lock proposal rows in id order before the chain head,
    which is always the last lock. A structural test and a concurrent IT cover this.
    A connection revoke spanning several grants rejects all of their pending rows in ONE
    set-based statement, so every row is locked before the first head write; a structural test
    forbids calling a transaction-joining, head-writing repository method from inside a loop.
  - *Residual (accepted):* `ORDER BY id FOR UPDATE` under READ COMMITTED re-checks a row that
    changed while waited on and can skip it, so the locked set may be smaller than the set first
    selected. The order of the locks actually taken is still ascending, so no cycle forms; the
    skipped row was decided by the other transaction. Low risk, no change.
