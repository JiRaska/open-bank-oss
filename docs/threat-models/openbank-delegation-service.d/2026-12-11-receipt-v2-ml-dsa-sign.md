- **2026-12-11: receipt v2 signer, ES256 + ML-DSA-87 (ADR-0403 D3 step 2).** The signer can emit
  receipt v2 behind `openbank.delegation.receipt.format` (default `v1`, so nothing changes until an
  operator flips it). The ML-DSA-87 half comes from a dedicated managed `ML_DSA_87` key, signed
  `ML_DSA_SHAKE_256` with message type `RAW` over the whole v2 signing input (at most 4096 bytes,
  refused above that before any key is called). V67 adds the nullable `ml_dsa_signature` column;
  the V62 immutability trigger already freezes it once a row is `SIGNED`.
  - *Spoofing (wrong or swapped key):* both halves are verified with the v2 verifier, against the
    public keys the signers report, before the row is stored; a half that does not verify leaves
    the row `PENDING` as `signature_mismatch`. The ML-DSA kid is derived from its own public key
    with a distinct prefix, so it cannot equal the ES256 kid, and boot refuses an ML-DSA key id
    equal to the ES256 key id or a key that is not an enabled `ML_DSA_87` sign/verify key.
  - *Tampering by downgrade:* v2 must be signed under a FRESH ES256 key published with
    `receiptVersion: 2`, so the step-1 key-based cutover applies. Pointing `kms-key-id` at the
    fresh key and publishing `v2CutoverAt` is an operator step. With `v1-kms-key-id` set, boot
    refuses v2 when the ES256 signing key resolves (by KMS ARN) to the v1 key; unset, boot logs a
    warning. Key distinctness (ES256 vs ML-DSA) is likewise checked on resolved ARNs, so an alias
    and an ARN naming one key cannot pass as two. An ML-DSA answer of the wrong length is refused
    as `signature_malformed` before verification.
  - *Elevation through IAM:* the workload role may sign with the ML-DSA key only under
    `kms:SigningAlgorithm = ML_DSA_SHAKE_256` and `kms:MessageType = RAW`, so `EXTERNAL_MU` is
    refused by policy as well as by code; it is not granted `kms:Verify` on that key, and boot
    requires the key to list `ML_DSA_SHAKE_256`.
  - *Repudiation / availability:* an unconfigured v2 under `signer=none` leaves receipts `PENDING`
    as `signer_unconfigured`, alerted as before; approvals are never blocked. Rollback is flipping
    back to `v1`; stored v2 receipts keep their ML-DSA half.
