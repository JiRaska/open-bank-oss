---
date: 2026-12-02
decision-status: proposed
delivery-status: partial
followup: "#18137 — the offline verifier, its test vector and the enforced approval-receipt-offline-verifier gate; then the published key set and the customer-edge receipt read"
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [payments, audit, crypto-keys, ai-agents]
summary: "An approved customer MCP payment proposal gets a bank-signed JCS/ES256 receipt from a non-exportable HSM key with published, time-bounded key ids, signed after commit via the outbox so signing never blocks approval."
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

**D1 — What is signed, and how.** The receipt is a JSON object of type
`openbank.mcp.proposal.receipt`, version `1`.

- **Fields.** `type`, `v`, `receiptId`, `proposalId`, `payloadSha256`, `mcpClientId`,
  `grantId`, `approvedAt`, `auditRef`, `kid` and `alg`.
  - `grantId` is the MCP_CLIENT delegation grant, which is the customer's mandate to that
    client.
  - `approvedAt` is the transition's `decidedAt`, as UTC RFC 3339 with a `Z` suffix.
  - `auditRef` is `{producer, seq, hash}` of the approval's audit event in delegation-service's
    hash chain.
  - `alg` is always `ES256`.

  It contains **no** party id, IBAN, name, amount or reference. Those are already bound through
  `payloadSha256`, and a receipt is designed to be forwarded. A holder who has the instruction
  can recompute the hash. A holder who has only the receipt learns nothing personal.
- **Canonicalisation.** RFC 8785, the JSON Canonicalization Scheme (JCS), applied to the object
  *without* its `signature` field. No other serialisation is ever signed or verified.
- **Domain separation.** The signing input is the ASCII bytes `openbank.mcp.proposal.receipt.v1`,
  then one `0x00` byte, then the JCS bytes. The type and version are also inside the signed
  body. So a signature from this key can never be replayed as any other statement, and a
  version 2 cannot be confused with version 1.
- **Envelope and encoding.** The published receipt is the signed object plus one field,
  `signature`. Its value is the JOSE ES256 encoding: base64url, without padding, of the raw
  64-byte `r || s` (RFC 7518 §3.4). The signing key returns DER-encoded ECDSA signatures, and
  the signer converts them to `r || s` before storing. A verifier removes `signature`, rebuilds
  the signing input and verifies.
- **Test vector.** A committed vector pins all of the above:
  `openbank-contracts/openbank-delegation-service/receipt-test-vector/`. It contains:
  - `receipt-keys.json`: the public key, with its `kid`, `notBefore` and `notAfter`
  - `receipt.json`: a signed receipt
  - `receipt.tampered.json`: the same receipt with `payloadSha256` changed, which must fail
  - `signing-input.txt`: the exact signing-input bytes, as hex

  It uses a throwaway test key whose private half was discarded. An implementation that does
  not verify `receipt.json` and reject the tampered copy is wrong.

**D2 — Key.** Receipts are signed with a dedicated, managed, non-exportable, HSM-backed
asymmetric key (P-256, sign/verify only).

- **Declaration.** The key and its key policy are declared in infrastructure-as-code, which
  ADR-0172 D3 requires of every new key. It is used through the existing `AnchorSigner` port
  pattern, with a separate key from the audit anchors so that the two compromise domains stay
  apart. The private key never leaves the HSM.
- **Publication.** Public keys are published as a key set with one entry per `kid`. Each entry
  carries a `notBefore` and a `notAfter`. delegation-service serves the set, customer-edge
  proxies it, and every published key is also committed under `openbank-contracts/`.
- **Rotation.** A new key and `kid` every 12 months, and immediately on any suspected
  compromise. The previous key's `notAfter` is set to the moment of rotation, after which it
  never signs again. Public keys stay published for the 10-year retention of payment evidence
  (ADR-0118). A verifier rejects a receipt whose `approvedAt` is outside its key's
  `[notBefore, notAfter)` window, so a key that has been retired or found compromised cannot
  vouch for a later approval.
- **Dev and test.** These profiles use a local EC key, as `LocalHmacAnchorSigner` does for
  anchors. The sandbox uses the managed key.

**D3 — Where and when it is signed.** delegation-service signs the receipt *after* the approval
commits, never inside the approval transaction.

- **At approval.** The approval transaction writes the proposal transition, its audit event
  (D5) and a `receipt` row in state `PENDING`, all in one commit (ADR-0003).
- **Signing.** A relay on the fleet outbox kernel (ADR-0050 / ADR-0327) claims and signs rows
  **individually**: one claim and one signing call per row, with per-row backoff
  (`next_attempt_at`). One failing row therefore never holds back the others; the queue does not
  stall on a single bad row. A signed row moves to `SIGNED` and emits
  `mcp.proposal.receipt-signed.v1`.
- **Customer read.** The customer-facing read (`GET …/proposals/{id}/receipt`, proxied by
  customer-edge) returns `PENDING` until the receipt is signed, then the full receipt.

**D4 — Failure mode.** Unavailability of the signing key never blocks, delays or rolls back an
approval. A receipt is evidence and is never dropped. Retries continue for each row, with
backoff, until it is signed. Two signals make lag visible:

- `openbank_outbox_oldest_age_seconds{service="delegation-receipt"}`. An alert fires when a
  receipt has been `PENDING` for more than 15 minutes.
- `openbank_delegation_receipt_stuck{reason}`. It counts rows whose attempts exceed a threshold,
  with a closed reason set: `signer_unavailable`, `canonicalisation_error` or `other`. It is
  alerted when non-zero, so a single row that keeps failing is named rather than hidden in an
  age.

A liveness gauge (ADR-0237) covers the relay.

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
- **Sign inside the approval transaction.** Rejected. The approval would depend on the signing
  key's availability and latency, the exact coupling ADR-0384 D0 avoided for the audit chain.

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
  `security` group, on the model of `audit-anchor-offline-verifier-unit-test`. It is delivered
  by #18137, not by the signing PR (#18015); until #18137 lands this ADR is `partial`.
  - It accepts the committed test vector.
  - It rejects:
    - the tampered copy
    - an altered field
    - a signature made with a foreign key
    - an unknown `kid`
    - an `approvedAt` outside the key's validity window
    - a wrong domain prefix
    - a DER-encoded signature where `r || s` is required
  - A missing signature gets its own outcome, distinct from success.

  Existing gates cover the rest: `event-contract-code-agreement` for the new event, the
  Flyway checks and the money-path threat model.

### Delivery check

Each line below is checked by its exit code, not its output. The first three are delivered by
#18137; until it lands they fail, which is what `delivery-status: partial` records.

- `python3 .github/scripts/verify-approval-receipt.py
  openbank-contracts/openbank-delegation-service/receipt-test-vector/receipt.json --keys
  openbank-contracts/openbank-delegation-service/receipt-test-vector/receipt-keys.json` prints
  `VERIFIED` and exits 0.
- The same command on `receipt.tampered.json` exits non-zero.
- `grep -n 'id: approval-receipt-offline-verifier' .github/gates/gates.yaml` prints a line with
  `mode: enforced`.
- `git grep -n 'hash-linked-outbox' -- openbank-delegation-service/src/main/resources/application.yaml`
  prints one line. That is D5.


## Amendment 2026-12-04: as built in #18009 / #18015

This amendment does not change the decisions. It records where the implementation diverged from
the original wording, after the outbox-cutover gate and independent review:

- **D3, signing queue.** The outbox kernel is not used. A second outbox table would have required
  pausing delegation's whole outbox dispatch for a cutover (gate `outbox-v2-cutover-quiesced`).
  The receipts table is its own work queue instead, the V25 business-signing shape: a scheduled
  signer leases due `PENDING` rows with `FOR UPDATE SKIP LOCKED` and signs each independently,
  with per-row exponential backoff and unbounded attempts. A row is signed only if its proposal
  was approved. Each signature is verified under the published key before it is stored.
- **D3, event name.** The signed fact is `PaymentProposalReceiptSigned` on the proposal topic.
  The working name `mcp.proposal.receipt-signed.v1` was not used.
- **D4, metrics and reasons.** Lag is `openbank_delegation_receipt_oldest_pending_age_seconds`,
  not the outbox age gauge. `openbank_delegation_receipt_stuck{reason}` uses the closed reason
  set `signer_unavailable`, `signer_unconfigured` (no managed key or window configured; the
  production default until the key is applied), `signature_mismatch` and `other`.
- **D2, key.** The `kid` is derived from the key's own public key (`kms-<16 hex of SHA-256(SPKI)>`),
  so configuration cannot point a `kid` at another key. The key spec is checked with `DescribeKey`
  at boot. A throwaway `local` signer refuses to boot outside dev and test.
- **D5, audit chain.** The links ride the existing `delegation_outbox` on their own topic,
  `openbank.delegation.audit-chain`, not a second outbox. A link that runs out of the outbox's
  bounded retries is counted and alerted critical (`DelegationAuditChainLinkDead`) and redriven per
  the runbook.
- **Cutover.** Receipts exist from the V62 deploy onward. Proposals approved before it have no
  receipt and none is created retroactively; D3's "every approval gets a receipt" applies from the
  deploy.
- **Evidence retention.** `delegation_approval_receipts` refuses DELETE and TRUNCATE by trigger,
  like the proposals table (V38).
- **Offline verifier.** `verify-approval-receipt.py` and its enforced gate
  `approval-receipt-offline-verifier` are delivered by #18137, not by the signing PR; until then
  this ADR is `delivery-status: partial`.
- `signed_at` on the receipt row comes from the database clock. It is operational metadata and not
  evidence: it is not in the signed body, which carries `approvedAt`.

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
