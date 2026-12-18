- **2026-12-18: receipt v2 signing ON in sandbox (ADR-0403 D3 step 2, #18533).** The sandbox
  manifest moves the receipt signer from `none` to `kms` and the format to `v2`: ES256 under a FRESH
  key that never signed v1 (no v1 receipt was ever signed in sandbox; the signer was `none`), the
  ML-DSA-87 half under its own `ML_DSA_87` key, and `v1-kms-key-id` naming the v1 key so boot refuses
  a v2 signer that resolves to it. All three are aliases, resolved and compared as ARNs at boot.
  - *Availability:* a misconfigured key fails the rollout at boot (key spec, usage, distinctness),
    never an approval; a KMS outage leaves rows `PENDING`, alerted as before.
  - *Rollback:* `DELEGATION_RECEIPT_SIGNER=none` (new rows wait `PENDING`); stored v2 receipts keep
    both halves. Never sign v1 under the v2 ES256 key.
