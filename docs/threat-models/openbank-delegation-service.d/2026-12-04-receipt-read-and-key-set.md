- **2026-12-04: approval-receipt read and published key set (ADR-0401 D2).** Two edge-only routes
  under the existing `delegation.proposal.read` action: the customer's own receipt (`PENDING` until
  signed) and the receipt key set.
  - *Information disclosure:* ownership is checked through the same lookup as the proposal read,
    so a stranger gets a 404, never a 403 that would confirm the id exists. The receipt carries no
    payee, IBAN or amount.
  - *Spoofing:* the key set is public material. It is served read-only, and retired keys are kept
    with `notAfter`.
  - *Tampering and repudiation:* nothing is signed outside the current key's published window, so
    a key that a verifier would refuse cannot vouch for an approval. Tests cover a missing window,
    an approval outside it, and a retired key without one.
