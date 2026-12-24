# Runbook 0038: encrypting the party tax id

`parties.tax_id` moves from plaintext to an OpenBao Transit ciphertext (#16898). Each step is separate and
reversible until the last one. Do not start a step before the check of the previous one passes.

| Step | Change | Check before going on |
|---|---|---|
| 1 | Release party-service with `V32`. Mode stays `plaintext`. | Pods ready; `tax_id_ciphertext` is null everywhere |
| 2 | Create the Transit key `party-tax-id`, its policy and the Kubernetes role (stack `sandbox-openbao`, runbook 0027), and store the index pepper (at least 32 random characters) | The role is bound to ServiceAccount `party-service` in namespace `party`; the policy grants only `encrypt` and `decrypt` |
| 3 | Set the address, CA file and pepper, and `PARTY_TAX_ID_STORAGE_MODE=dual` | A new party has a ciphertext; `openbank_party_tax_id_seal_failed_total` stays 0 |
| 4 | Take a database backup and confirm it restores. Set `PARTY_TAX_ID_BACKFILL_ENABLED=true` | `openbank_party_tax_id_unverified_rows` is reported and reaches 0; no `outcome="mismatch"` |
| 5 | Set `PARTY_TAX_ID_STORAGE_MODE=encrypted` and switch the backfill off | A new party has `tax_id` null; search and the Art. 15 export find it |
| 6 | Release the contract change, which removes the plaintext | Its migration refuses to run while any plaintext lacks `tax_id_verified_at` |

A missing gauge means that no backfill run has finished; it does not mean 0 rows.

## Rolling back

- Steps 3 and 4: set the mode to `plaintext`. Every row still has its plaintext. Keep the address and the
  pepper set, so that the export can still open existing ciphertexts.
- Step 5: set the mode to `dual`. Rows created while it was `encrypted` have a ciphertext only, so the key
  must stay available. Do not drop the columns.
- Step 6 cannot be undone from the running database. The only source is the backup from step 4.

## Backfill outcomes

| `outcome` | Meaning | Action |
|---|---|---|
| `verified` | The ciphertext opened and equals the plaintext | none |
| `failed` | The key service refused or was unreachable | It is retried in the next run |
| `changed_meanwhile` | The row changed after it was read, for example by an erasure | none |
| `mismatch` | A ciphertext or index does not match its plaintext | Stop. Find out which pepper or key wrote it before going on |

The run refuses to start when the key does not tie a ciphertext to its party (`backfill refused` in the log).

Never delete the key or change the pepper: every ciphertext depends on the first and every index on the second.
