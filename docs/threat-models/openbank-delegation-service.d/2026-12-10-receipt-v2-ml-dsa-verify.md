- **2026-12-10: receipt v2 verify path, ES256 + ML-DSA-87 (ADR-0403 D2 to D4, step 1).** Every
  verifier now accepts receipt format v2: the v1 body with `v: 2`, `alg: ES256`, a fresh `kid`,
  `mlDsaAlg: ML-DSA-87` and `mlDsaKid`, plus an `mlDsaSignature` over the same domain-separated
  JCS bytes as the ES256 `signature` (domain `openbank.mcp.proposal.receipt.v2`, at most 4096
  bytes, RAW ML-DSA only). The signer still emits v1; nothing on the signing path changes.
  - *Spoofing (quantum forgery of ES256):* a v2 receipt needs both halves. The offline verifier
    checks ML-DSA-87 through an ML-DSA-capable `cryptography` backend; without one it reports
    `PARTIALLY VERIFIED (classical only)` with exit 3, never VERIFIED. A v2 receipt missing any
    ML-DSA field is REJECTED, not partial.
  - *Tampering by downgrade (mitigated):* an attacker who can forge ES256 could strip
    `mlDsaSignature`, relabel the body v1 and re-sign it under the same kid. Cutover is by key:
    v2 is signed under a fresh ES256 key marked `receiptVersion: 2`, and a v1 receipt under such
    a key, or under any key valid past the published `v2CutoverAt`, is REJECTED, in the Python
    verifier and in the Kotlin helper alike. An unmarked legacy key still verifies v1. Reusing the
    same EC public key under distinct kids is refused, so renaming a v2 key to a legacy kid cannot
    bypass that guard. Tests run both downgrade forms and expect rejection or an unverifiable key
    set, and fail when the guards are removed. Kotlin verification returns false on malformed JCS
    rather than throwing through the Boolean decision boundary.
  - *Algorithm confusion:* `alg` and `mlDsaAlg` are pinned, `mlDsaKid` must differ from `kid`,
    each key entry must match the role it is resolved for (an EC entry never serves the ML-DSA
    check and vice versa), and signature and key lengths are fixed.
  - *Supply chain:* the offline gate installs a hash-pinned `cryptography` into a private venv;
    the verifier itself stays standard-library-only for ES256.
