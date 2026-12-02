---
date: 2026-12-02
decision-status: proposed
delivery-status: planned
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [payments, audit, crypto-keys, ai-agents]
summary: "An approved customer MCP payment proposal gets a bank-signed receipt (ECDSA P-256, non-exportable KMS key, published key ids), signed after commit via the outbox so KMS never blocks approval; verifiable offline."
---

# ADR-0401 — Signed approval receipts for customer MCP payment proposals

## Context

ADR-0383 decided that a customer MCP client may only *propose* a payment and that the customer
authorises it with SCA in the app. ADR-0384 decided how that channel is observed, and ADR-0323
how a producer hash-links its own audit events. None of them gives the customer, the client
that proposed the payment or an operator a portable proof of *what the bank approved*. The
approval is recorded in delegation-service's database and in the audit trail, which only the
bank can read. When a customer later disputes "I approved 120 EUR, not 1 200 EUR", the only
evidence is the bank's own record.

This ADR adds a receipt: a statement the bank signs at approval and anyone can verify offline
with a published public key. The signed proposal identity, `payloadSha256`, already binds the
exact instruction the customer saw. It is computed on creation and re-supplied by the app on
approval (`PaymentProposalService.approve(id, partyId, payloadSha256)`).

Adjacent decisions and why they do not cover this:

- **ADR-0021 / ADR-0086.** The customer's SCA signature binds amount and payee to the
  *customer's* device key. It proves the customer consented, and it is verified inside the
  bank. It is not a bank statement that the bank accepted that exact payload.
- **ADR-0133 / ADR-0323 / ADR-0031 D5.** The hash chain and its signed anchors prove that the
  audit log was not altered. An anchor covers a range of entries and is meant for an auditor. It
  is not a per-approval document a customer can hold.
- **ADR-0162.** PAdES sealing signs rendered PDF documents with OpenBao PKI. A receipt is a
  small machine-readable statement, not a document, and is considered as an alternative below.
- **ADR-0172.** This is the key inventory. Its preference order (no key → per-act leaf
  certificate → … → long-lived key) requires a new long-lived key to justify why it cannot sit
  higher. The justification is under Alternatives.

## Decision

We will issue one signed receipt for every customer MCP payment proposal that reaches
`APPROVED`.

**D1 — What is signed.** The receipt is a canonical JSON statement, `mcp.proposal.receipt.v1`,
with sorted keys, no insignificant whitespace and UTF-8 encoding:

- `receiptId`
- `proposalId`
- `payloadSha256`
- `mcpClientId`
- `grantId`: the MCP_CLIENT delegation grant, which is the customer's mandate to that client
- `approvedAt`: the transition's `decidedAt`
- `auditRef`: `{producer, seq, hash}` of the approval's audit event in delegation-service's
  hash chain
- `keyId`
- `alg`: always `ES256`

It contains **no** party id, IBAN, name, amount or reference. Those are already bound through
`payloadSha256`, and a receipt is designed to be forwarded. A holder who has the instruction can
recompute the hash. A holder who has only the receipt learns nothing personal.

**D2 — Key.** The signing key is a dedicated AWS KMS asymmetric key (`ECC_NIST_P256`,
`SIGN_VERIFY`). It is declared in OpenTofu with its key policy, which ADR-0172 D3 requires of
every new key. It is used through the existing `AnchorSigner` port pattern
(`AwsKmsAnchorSigner`, `ECDSA_SHA_256`), with a separate key from the audit anchors so that the
two compromise domains stay apart.

- The private key never leaves KMS.
- Public keys are published by `keyId` in a versioned key set. delegation-service serves it,
  customer-edge proxies it, and every published key is also committed under
  `openbank-contracts/`.
- Rotation creates a new key and a new `keyId`. Old public keys stay published for the 10-year
  retention of payment evidence (ADR-0118), so old receipts stay verifiable.
- The dev and test profiles use a local EC key, as `LocalHmacAnchorSigner` does for anchors.
  The sandbox uses KMS.

**D3 — Where and when it is signed.** delegation-service signs the receipt *after* the approval
commits, never inside the approval transaction. The approval transaction writes the proposal
transition, its audit event (D5) and a `receipt` row in state `PENDING`, all in one commit
(ADR-0003). A relay on the fleet outbox kernel (ADR-0050 / ADR-0327) claims each `PENDING` row,
calls KMS `Sign` over the canonical bytes and stores the signature with the row moving to
`SIGNED`. It then emits `mcp.proposal.receipt-signed.v1`. The customer-facing read
(`GET …/proposals/{id}/receipt`, proxied by customer-edge) returns `PENDING` until the receipt is
signed, then the full receipt.

**D4 — Failure mode.** A KMS outage never blocks, delays or rolls back an approval. Claims back
off and retry indefinitely, as the audit relay does. A receipt is evidence and is never dropped.
The relay exposes `openbank_outbox_oldest_age_seconds{service="delegation-receipt"}`. An alert
fires when a receipt has been `PENDING` for more than 15 minutes, and a liveness gauge
(ADR-0237) covers the relay.

**D5 — Prerequisite slice.** delegation-service opts in to the ADR-0323 hash-linked audit
publisher (`openbank.audit.publisher=hash-linked-outbox`), as mcp-service does in ADR-0384 D0.
That gives the approval an `auditRef`. Receipts ship only after that slice. The receipt never
carries an `auditRef` that is absent or made up.

## Alternatives considered

- **Sigstore keyless** (ADR-0172 rank 1, no key). Rejected. The signing identity would be a
  workload OIDC identity, and every signature would be logged in the public Rekor transparency
  log. That publishes the timing and volume of a bank's customer approvals to the internet.
  Verification would also depend on an external service's trust root rather than a key the
  bank publishes.
- **Per-act leaf certificate from OpenBao PKI** (ADR-0172 rank 2, the ADR-0162 seal path).
  Rejected for now. It does not remove the long-lived key, it moves it into the CA. The verifier
  then needs a chain and a time-validity rule on top of the signature, and the sandbox PKI is the
  same development keystore ADR-0162's adapter warns is not evidence. It becomes the better
  choice if the bank adopts a qualified seal (eIDAS), and this ADR would then be superseded.
- **No new key: the receipt is just the audit-chain position, and the signed anchor proves it.**
  Rejected. An anchor is signed per range and only later, so a receipt could not be verified
  until the next anchor. Proving inclusion would also require the holder to obtain audit-log
  entries, which are personal data of other customers.
- **Sign inside the approval transaction.** Rejected. The approval would depend on KMS
  availability and latency, the exact coupling ADR-0384 D0 avoided for the audit chain.

## Consequences

**Positive**
- A customer, the proposing client or a dispute handler can prove what the bank approved
  without trusting the bank's database.
- The approval path keeps its current availability. Receipt lag is visible and alerted.

**Negative**
- One more long-lived signing key to inventory and rotate. ADR-0172's "no key ceremony" gap
  applies to it too.
- Approval and receipt are eventually consistent. Clients must handle `PENDING`.
- The prerequisite (D5) is a slice about as large as ADR-0384 D0.

**Neutral**
- The gate is a new offline verifier, `verify-approval-receipt.py --self-test`, enforced in the
  `security` group from the implementation PR, on the model of
  `audit-anchor-offline-verifier-unit-test`. It accepts a clean receipt and rejects:
  - an altered field
  - a swapped `payloadSha256`
  - a signature made with a foreign key
  - an unknown `keyId`
  - a missing signature, with its own outcome distinct from success
  - a non-canonical encoding

  Existing gates cover the rest: `event-contract-code-agreement` for the new event, the
  Flyway checks and the money-path threat model.

### Delivery check

- `grep -n 'id: approval-receipt-offline-verifier' .github/gates/gates.yaml` prints a line with
  `mode: enforced`.
- `git grep -n 'hash-linked-outbox' -- openbank-delegation-service/src/main/resources/application.yaml`
  prints one line. That is D5.
- In the sandbox, for an approved proposal, `GET /api/v1/payment-proposals/{id}/receipt`
  returns `status: SIGNED`. `python3 .github/scripts/verify-approval-receipt.py <receipt.json>
  --keys openbank-contracts/openbank-delegation-service/receipt-keys.json` prints `VERIFIED`, and
  the same command on a copy with one changed field prints a rejection.

## Compliance impact

- PCI DSS: not applicable. No card data is in scope; the receipt carries no PAN.
- DORA: not applicable as a new obligation. The receipt relay is one more monitored component
  under the existing ICT risk framework.
- GDPR: the receipt deliberately omits personal data (D1), so forwarding it discloses nothing
  personal. Erasure is unaffected, because the receipt holds no subject identifier.
- PSD2: supports evidence of what the customer authorised under the ADR-0383 propose-and-SCA
  flow. It does not replace the customer's SCA, which remains the authorisation.
- CNB: not applicable.

## References

- ADR-0383, ADR-0384, ADR-0323, ADR-0133, ADR-0031 D5, ADR-0162, ADR-0172, ADR-0118, ADR-0003,
  ADR-0050, ADR-0237
- Issue #16605
