- **2026-12-10: receipt v2 verify path, ES256 + ML-DSA-87 (ADR-0403 D2 to D4, step 1).** Every
  verifier now accepts receipt format v2: the v1 body with `v: 2`, `alg: ES256`, a fresh `kid`,
  `mlDsaAlg: ML-DSA-87` and `mlDsaKid`, plus an `mlDsaSignature` over the same domain-separated
  JCS bytes as the ES256 `signature` (domain `openbank.mcp.proposal.receipt.v2`, at most 4096
  bytes, RAW ML-DSA only). The signer still emits v1. The shared v1 JCS helper now also refuses lone
  surrogates, nesting beyond 64 levels and output above its caller-supplied bound (65,536 chars by
  default); this is intentional compatibility hardening for direct callers and unusually large or
  malformed statements, while the committed v1 signing vector remains byte-identical.
  - *Spoofing (quantum forgery of ES256):* a v2 receipt needs both halves. The offline verifier
    checks ML-DSA-87 through an ML-DSA-capable `cryptography` backend; without one it reports
    `PARTIALLY VERIFIED (classical only)` with exit 3, never VERIFIED. A v2 receipt missing any
    ML-DSA field is REJECTED, not partial.
  - *Tampering by downgrade (mitigated):* an attacker who can forge ES256 could strip
    `mlDsaSignature`, relabel the body v1 and re-sign it. Cutover is by key: v2 is signed under a
    fresh ES256 key marked `receiptVersion: 2`, and the key set's `v2CutoverAt` is published,
    required when any v2 key exists. A v1 receipt verifies only under an unmarked ES256 key whose
    `notAfter` is at or before `v2CutoverAt`, with `approvedAt` before it; a set with a v2 key and
    no cutover rejects every v1 receipt (fail closed). Same rule in the Python verifier and the
    Kotlin helper; tests run the downgrade, expect REJECTED, and fail when the guard is removed.
    Reusing the same EC public key under distinct kids is refused, so renaming a v2 key to a legacy
    kid cannot bypass that guard. Kotlin verification returns false on malformed JCS rather than
    throwing through the Boolean decision boundary.
  - *Expired or not-yet-valid keys:* both v1 and v2 require each selected key to carry a non-empty,
    ordered `notBefore`/`notAfter` window containing the signed `approvedAt` (`notBefore` inclusive,
    `notAfter` exclusive). A v2 receipt must lie in both the ES256 and ML-DSA windows; missing or
    malformed time metadata fails closed.
  - *Algorithm confusion:* `alg` and `mlDsaAlg` are pinned, `mlDsaKid` must differ from `kid`,
    each key entry must match the role it is resolved for (an EC entry never serves the ML-DSA
    check and vice versa), ML-DSA entries require `use: sig`, and signature and key lengths are
    fixed. ES256 keys must match every P-256 domain parameter, not merely advertise an EC key or
    a 256-bit field.
  - *Unicode differential and resource exhaustion:* malformed UTF-16 lone surrogates are rejected
    in JCS member names and values, before UTF-8 replacement characters can make two inputs share
    signed bytes. Canonicalization has a nesting limit and a caller-supplied output bound checked
    before each append; v2 bounds it to the remaining signing-input budget instead of allocating
    first and checking afterward.
  - *Supply chain:* the offline gate installs a hash-pinned `cryptography` into a private venv;
    the verifier itself stays standard-library-only for ES256.
