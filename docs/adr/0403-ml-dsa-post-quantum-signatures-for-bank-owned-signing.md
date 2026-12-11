---
date: 2026-12-10
decision-status: accepted
delivery-status: partial
followup: "#18533 — publishers and remaining audit-anchor/IR verifiers still need dual ML-DSA emission or verification; deployment and fresh-key cutovers remain operational steps"
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [security, crypto-keys, payments, compliance]
summary: "Bank-signed long-lived evidence (receipts, audit anchors) gets a second ML-DSA-87 signature beside ES256; protocol-bound signatures stay classical as dated exceptions; tokens wait until Keycloak and verifiers support ML-DSA."
---

# ADR-0403 — ML-DSA post-quantum signatures for bank-owned signing

## Context

ADR-0172 is the key inventory of record and sets custody and rotation per key class; it does
not choose signature algorithms against a quantum adversary. ADR-0391 moved token signing to
ES256 and pinned the algorithm on every verifier; its scope is OIDC tokens, and it closed the
RSA question, not the quantum one. ADR-0401 fixed approval receipts as JCS/ES256 from a
non-exportable AWS KMS key, verified offline by a third party with
`.github/scripts/verify-approval-receipt.py`. None of the three decides what replaces ECDSA,
where, or in what order. That is this ADR.

ECDSA on any curve, P-256 or P-384, falls to the same cryptographically relevant quantum
computer as RSA. ML-DSA (FIPS 204) is the standardised replacement. NSA's CNSA 2.0 names
ML-DSA-87 for national security systems; the bank is not one, so CNSA 2.0 is the direction we
follow, not an obligation we are under. No regulatory deadline binds this bank today.

What a quantum adversary can do differs by signature lifetime, and that decides priority:

- A **short-lived token** (minutes) has to be forged while it is still accepted. The threat
  exists only once a quantum computer exists, and rotating the issuer key then ends it.
- A **long-lived signed record** can be collected today and forged or repudiated later. A
  signature that must prove something in a dispute years from now is exposed now.

Measured on `origin/main` (2026-12-10):

- Every service builds with `jvmToolchain(25)` and runs on `eclipse-temurin:25`. JDK 24 added
  ML-DSA to the default provider (JEP 497): signing and verifying in-process need no dependency.
- The derived inventory has 38 `code-signer` rows for 38 distinct Kotlin/Java files: 35 under
  `openbank-*/src/main` and three in the Keycloak extension. By who controls the algorithm:
  - **Bank format, bank signer**: delegation-service receipts (ADR-0401; delegation-service is a
    money-path service with a threat model) and `openbank-libs-fincrime` `CountShadowEpoch`
    (Ed25519 evidence from a trusted publisher, verified in-house), and audit-service's
    chain anchors (`AwsKmsAnchorSigner`, KMS `ECDSA_SHA_256`; ADR-0031 D5 and ADR-0133), the
    tamper-evidence root of the whole audit trail, checked offline by the enforced gate
    `audit-anchor-offline-verifier-unit-test`.
  - **Fixed by a counterparty or standard**: Mastercard OAuth signing (scheme), APNs (Apple),
    PAdES seal and PSD2 QSeal (eIDAS qualified certificates), mdoc (ISO 18013-5), SCA device
    assertions and staff/customer passkeys (WebAuthn authenticators), AP2 (protocol), agent
    SVIDs (SPIFFE), DPoP proofs from external clients, QRlessPay descriptors (ADR-0095; signed by keys on customer phones).
  - **Token issuance**: Keycloak 26.6.3 to 26.8.2 in this tree. None signs tokens with ML-DSA.
    `HostedBankCustody` verifies customer-realm tokens and waits for the bank-owned issuer under D7.
    The hosted-bank client assertions and DPoP proofs in `HostedBankTransitProof` are short-lived
    authentication material to the bank's own Keycloak (signed via OpenBao Transit ES256), so they
    wait for Keycloak and Transit ML-DSA under D7 as well.
- The receipt verifier is **Python standard library only, by design** (its own docstring: "a
  customer, a proposing client or a dispute handler runs on their own machine"). The standard
  library has no ML-DSA. It is held to its rejection paths by the enforced gate
  `approval-receipt-offline-verifier`.
- AWS KMS offers ML-DSA-44/65/87 keys with `ML_DSA_SHAKE_256`; a RAW message is capped at
  4,096 bytes, while `EXTERNAL_MU` accepts a separately computed 64-byte message representative.

To confirm before the step that depends on each: ML-DSA availability and per-request price in
the receipt key's region; which Keycloak release signs with ML-DSA; OpenBao Transit ML-DSA.

## Decision

We will add ML-DSA where the bank owns both the format and the signer, longest-lived evidence
first, and keep everything else classical as a dated, declared exception.

**D1 — Parameter set by lifetime.** Long-lived evidence uses **ML-DSA-87**. Online tokens will
use **ML-DSA-65** when issuer and verifiers support it: ML-DSA-87's 4,627-byte signature on
every request buys nothing for a credential that expires in minutes.

**D2 — Dual signature, not replacement.** Bank evidence carries the existing classical signature
AND an ML-DSA-87 signature over the same canonical bytes. Once D3 step (3) is reached, a verifier
requires both, so a flaw in either scheme alone does not make a record forgeable. ML-DSA
implementations are young, and verifiers that know only ES256 keep working during the migration.
Dropping the classical half is a later, separate decision.

For an approval receipt, `v: 2` has this exact wire format:

- The signed body keeps the v1 fields, with `v: 2`, `alg: "ES256"` and the classical `kid`, and
  adds `mlDsaAlg: "ML-DSA-87"` plus a distinct `mlDsaKid`. The envelope keeps the v1 `signature`
  and adds `mlDsaSignature`: unpadded base64url of the raw 4,627-byte FIPS 204 signature.
- The signing input is the ASCII bytes `openbank.mcp.proposal.receipt.v2`, one `0x00` byte, then
  the RFC 8785 JCS bytes of the body with BOTH `signature` and `mlDsaSignature` removed. ES256
  and ML-DSA-87 sign those identical bytes; ML-DSA uses the pure form with an empty context.
- The key set carries the ML-DSA key as a separate entry: `kid` equal to `mlDsaKid`,
  `alg: "ML-DSA-87"`, `use: "sig"`, `publicKey` as unpadded base64url of the raw 2,592-byte public
  key, and the same `notBefore`/`notAfter` rules as the EC entry. A v2 verifier resolves and checks
  the validity windows of both keys independently.
- The ES256 key that signs v2 is a fresh key marked `receiptVersion: 2`, and the key set publishes
  a top-level `v2CutoverAt`, required as soon as any key carries that mark. A v1 receipt verifies
  only under an unmarked ES256 key whose `notAfter` is at or before `v2CutoverAt` and with
  `approvedAt` before it; a set with a marked key and no `v2CutoverAt` rejects every v1 receipt.
- The complete signing input MUST be at most 4,096 bytes. The signer uses KMS
  `ML_DSA_SHAKE_256` with `MessageType: RAW`; an oversized v2 receipt is rejected rather than
  silently switching to `EXTERNAL_MU`. This keeps JDK 25 and offline verification interoperable.
  A future evidence format that needs `EXTERNAL_MU` must specify that mode and its μ computation
  explicitly instead of reusing the receipt rule.
- A v2 verifier pins values and rejects (exit 1) anything else: `alg` exactly `ES256`, `mlDsaAlg`
  exactly `ML-DSA-87`, `mlDsaKid` different from `kid`, the key entry resolved for each check
  carrying the matching `alg` (an EC entry is never used for ML-DSA or the reverse), a
  4,627-byte ML-DSA signature and a 2,592-byte public key. A v2 receipt lacking `mlDsaAlg`,
  `mlDsaKid` or `mlDsaSignature` is REJECTED (exit 1), never PARTIALLY VERIFIED.

**D3 — Order: verify, then sign, then require.** (1) Verifiers accept v1 and verify both
signatures on v2 without yet refusing v1; a v2 receipt missing either signature is malformed.
(2) The signer emits both on every new v2 receipt, under a FRESH ES256 `kid` that has never
signed a v1 receipt; the key set marks it `receiptVersion: 2`. The last v1 key's `notAfter` is
set to the cutover instant. (3) Verifiers require v2 with both valid signatures for every key
marked `receiptVersion: 2`, and refuse v1 under any such key or any key whose validity window
reaches past cutover. A v1 verifier must reject, not misread, a v2 receipt.

The cutover is decided by the key, not by `approvedAt`: `approvedAt` sits inside the signed body,
so a forger who can break ES256 can backdate it, but cannot place a v1 receipt under a v2-only key
or extend a retired key's published window. This bounds the downgrade to receipts genuinely
issued before cutover; those stay ES256-only and so remain forgeable by a quantum adversary, which
D5 accepts.

For `CountShadowEpoch`, the canonical input is the unchanged `CountShadowEpoch.signingInput()` bytes.
Ed25519 and ML-DSA-87 sign exactly those bytes; ML-DSA is the pure JCA `ML-DSA-87` form with an empty
context, never HashML-DSA. Before enforcement an absent ML-DSA half remains valid and observable as
`mlDsaVerified = false`; a present half with no trusted key, the wrong parameter set, or an invalid
signature is rejected even when Ed25519 is valid. Once a fresh signer `keyId` requires ML-DSA, absence
under that key is rejected too.

The legacy envelope digest stays `openbank.fincrime.signed-count-shadow-epoch.v1` byte-for-byte when
`mlDsaSignature` is absent. A present ML-DSA half joins that same versioned envelope's canonical digest;
it does not silently redefine a historical digest. Historical JSON without the new field remains valid.

The CountShadow cutover has four mandatory operational gates: release and deploy the verifier to every
replica; provision and verify the corresponding ML-DSA-87 trust on every replica; begin dual publication
under a fresh `signerKeyId` (or an equivalently explicit versioned cutover); require ML-DSA only for that
fresh key/version. A classical-only key with history never becomes dual-required. Retired classical and
ML-DSA public keys remain in verifier trust for the full retention of every row they authenticate;
rotation does not rewrite history, and removing a still-needed key intentionally makes its rows unreadable.

**D4 — The offline verifier stays installable-free for ES256.** The ES256 half keeps verifying
with the standard library alone. The ML-DSA half uses `cryptography` with a backend that implements
ML-DSA-87: 47 only on AWS-LC/BoringSSL builds, 48 or newer also on OpenSSL 3.5+; merely installing the package is not sufficient because some builds
and wheels do not provide that backend. The verifier detects the actual capability, not just the
package version. Without it, a v2 receipt gets the distinct `PARTIALLY VERIFIED (classical only)`
outcome and exit code 3, never VERIFIED; exit 0 remains exclusive to full VERIFIED. Exit 3 applies
only when every v2 field is present and well-formed and the backend alone is missing. A v1 receipt
keeps its existing ADR-0401 outcome. We do not hand-write FIPS 204 in Python: a hand-rolled lattice
verifier is more risk than the dependency.

**D5 — Scope now.** Receipts first, then audit chain anchors (same KMS pattern, the longest
retention in the estate), then `CountShadowEpoch`, then product IR revision signatures
(`OpenBaoTransitIrSigner`, ADR-0352; a pinned revision binds contracts for their whole life,
and Transit ML-DSA support is confirmed first). Receipts signed before D3 step (2)
keep only ES256; re-signing or timestamping them is out of scope.

**D6 — Everything else is a declared exception**, registered in the signing-algorithm inventory's exception gate (#17922,
`check-signing-algorithm-exceptions.py`) with
the party that fixes the algorithm and a review date, and moved when that party supports a
post-quantum algorithm. Supply-chain signatures (cosign on the KMS key, ADR-0121) are outside
this ADR.

**D7 — Tokens wait.** No ML-DSA token change until Keycloak signs with ML-DSA and jose4j and
Quarkus OIDC verify it; ADR-0391's ES256 pin stands until then.

**D8 — Cost ceiling.** No dedicated HSM appliance, no re-signing of history, no ML-DSA-87 on
tokens, and no new paid service for this ADR: KMS keys at standard rates and the JDK provider.

## Alternatives considered

- **ML-DSA-87 everywhere, single signature.** Matches CNSA 2.0 on paper. Rejected: most of the
  inventory cannot move because a counterparty fixes the algorithm, and a single young scheme
  makes one implementation flaw a forgery.
- **ES384 (P-384) now.** CNSA 1.0, one runbook run. Rejected as the main path: no change in
  quantum exposure. Kept available if a counterparty asks for CNSA 1.0.
- **Wait for composite JOSE/COSE standards.** Rejected for receipts: the format is ours, and
  waiting leaves the longest-lived signatures exposed.
- **Wait for Keycloak and move everything together.** Rejected: tokens are the lowest-risk
  signatures here, so waiting on them delays the highest-risk ones.
- **Dedicated HSM (CloudHSM or similar) for ML-DSA keys.** Rejected by D8: an always-on appliance
  costs orders of magnitude more than KMS for a signing volume of one call per approved proposal.

## Consequences

**Positive**
- Receipts, the bank's longest-lived customer-facing evidence, resist forgery by a future
  quantum adversary on the existing JDK and KMS, with no new runtime service.
- Every remaining classical signature is listed, owned and dated rather than implicit.

**Negative**
- Receipts grow by about 6.2 KB (base64 of a 4,627-byte signature); the published key set by
  about 3.5 KB per ML-DSA-87 public key.
- Third parties get the post-quantum guarantee only with an extra package installed; without
  it they get the classical one, stated as such.
- Two keys, two signer failure modes and two rotation schedules to monitor per surface.
- delegation-service is money-path: its threat model is amended in the same PR as D3 step (2),
  and that PR needs two approvals. That PR also adds the dedicated ML-DSA key's custody and
  rotation to ADR-0172's key inventory before the key is created.

**Neutral**
- Receipts already issued stay ES256-only. Token signing keeps the ADR-0391 ES256 pin.

**Performance and cost** (receipt volume is one signature per approved proposal)
- Signing runs after commit via the receipt work queue (ADR-0401 as built), so the extra KMS call
  never adds latency to an approval. The delivery PR measures in-process ML-DSA verification on
  the supported runtime rather than assuming a latency budget.
- One additional KMS asymmetric key (single-digit USD per month) plus per-request charges;
  ML-DSA request pricing differs from ECC and is to be read from the KMS price list before
  step (2). At thousands of receipts a month this stays in the cents-to-dollars range.
- Storage: about 6 GB per million receipts. Tokens, deliberately deferred, are where ML-DSA
  would cost real bandwidth and header budget on every call.

**Gates**
- `approval-receipt-offline-verifier` (enforced) gains a committed v2 test vector: dual-signed
  must verify; ES256-valid with a tampered ML-DSA half must be REJECTED; ML-DSA absent from the
  environment must give PARTIALLY VERIFIED and exit 3, never VERIFIED or exit 0; a v1 receipt
  under a `receiptVersion: 2` key, a stripped ML-DSA field and each pinned-value mismatch must be
  REJECTED. The gate runner REQUIRES the ML-DSA backend: when it is missing the self-test fails
  rather than skipping the ML-DSA cases. The backend-absent case is produced inside the self-test
  by hiding the backend from the verifier, so one run covers both. `min_subjects` rises with the
  case count.
- The signing-algorithm inventory (#17922, enforced) carries a post-quantum status per row,
  including rows for in-code signers (receipts, audit anchors, `CountShadowEpoch`, the IR signer):
  `dual` (with evidence), `pending-dual` (D5 scope), `classical-exception` (counterparty and
  review date) or `pending-issuer` (tokens); a row without one fails.

### Delivery check

- `python3 .github/scripts/verify-approval-receipt.py --self-test` lists the three v2 cases above
  and exits 0; with the ML-DSA half of the vector flipped, it exits 1. With the ML-DSA backend
  absent, verifying the otherwise valid dual-signed v2 vector reports PARTIALLY VERIFIED and exits 3.
- `git grep -n 'ML_DSA_87' openbank-delegation-service/src/main` is non-empty, and the receipt
  signer's boot check rejects a KMS key whose spec is not `ML_DSA_87`.
- Every row of `openbank-admin-ui/signing-algorithm-inventory.json` carries a post-quantum
  status, and every `classical-exception` row names its counterparty and review date.

## Compliance impact

- PCI DSS: not applicable — no cardholder-data path changes; card-scheme signatures are
  declared exceptions under D6.
- DORA:    ICT risk management: a dated, owned plan to replace cryptographic algorithms, with
  each remaining classical use recorded as an exception.
- GDPR:    not applicable — no personal data processing changes.
- PSD2:    not applicable — QSeal and SCA signatures are unchanged exceptions under D6.
- CNB:     not applicable — no reporting or supervisory interface changes.

## References

- ADR-0031, ADR-0095, ADR-0121, ADR-0133, ADR-0172, ADR-0352, ADR-0391, ADR-0401
- FIPS 204 — Module-Lattice-Based Digital Signature Standard (ML-DSA)
- JEP 497 — Quantum-Resistant Module-Lattice-Based Digital Signature Algorithm
- AWS KMS developer guide — ML-DSA keys
- NSA CNSA 2.0 algorithm suite and FAQ
- #17922 — signing-algorithm inventory and exception gate
