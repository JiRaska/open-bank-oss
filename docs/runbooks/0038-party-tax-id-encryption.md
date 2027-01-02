# Runbook 0038: encrypting the party tax id

`parties.tax_id` moves from plaintext to an OpenBao Transit ciphertext (#16898). Each step is separate and
reversible until the last one. Do not start a step before the check of the previous one passes.

| Step | Change | Check before going on |
|---|---|---|
| 1 | Release party-service with `V32`. Mode stays `plaintext`. | Pods ready; `tax_id_ciphertext` is null everywhere |
| 2 | Create the Transit key `party-tax-id`, its policy and the Kubernetes role (stack `sandbox-openbao`, runbook 0027), and store the index pepper (at least 32 random characters) | The role is bound to ServiceAccount `party-service` in namespace `party`; the policy grants only `update` on `encrypt` and `decrypt`. It must not grant `create`: with it, a mistyped key name creates a new key instead of failing |
| 3a | Set `PARTY_TAX_ID_OPENBAO_ADDRESS`, `PARTY_TAX_ID_OPENBAO_CA_FILE` and `PARTY_TAX_ID_INDEX_PEPPER` (from the secret store). The mode stays `plaintext`. Promote fully | Every replica runs this version, and none logs `No usable tax id index pepper` |
| 3b | In a second rollout set only `PARTY_TAX_ID_STORAGE_MODE=dual` | A new party has a ciphertext; `openbank_party_tax_id_seal_failed_total` stays 0 |
| 4 | Take a database backup and confirm it restores. Set `PARTY_TAX_ID_BACKFILL_ENABLED=true` | `openbank_party_tax_id_unverified_rows` is reported and reaches 0; no `outcome="mismatch"` |
| 5 | Only while the daily OpenBao snapshot runs and after a passed restore test (runbook 0044), because a database backup does not contain the key: set `PARTY_TAX_ID_STORAGE_MODE=encrypted` and switch the backfill off | A new party has `tax_id` null; search and the Art. 15 export find it |
| 6 | Release the contract change, which removes the plaintext | Its migration refuses to run while any plaintext lacks `tax_id_verified_at` |

### Creating the index secret (step 2)

It is a random value in its own OpenBao entry, `openbank/party-tax-id`, field `INDEX_PEPPER`. Create it once, **before
the ExternalSecret is merged**, with an identity that may write there. The value is held in a shell variable only, so
nobody sees it. A failed generator writes nothing, and `-cas=0` refuses to replace an entry that already exists:

```sh
P="$(openssl rand -hex 32)"
[ "${#P}" -eq 64 ] && printf %s "$P" | bao kv put -mount=openbank -cas=0 party-tax-id INDEX_PEPPER=-
unset P
```

If the command says that the check-and-set parameter did not match, an entry is already there. Do not overwrite it:
check its length first. An entry with a wrong length may be replaced only while no row has a blind index.

Then the ExternalSecret `party/party-tax-id-index` becomes `Ready` within an hour. Check that and the length only (64),
never the value. Without the value the ExternalSecret stays in error and the party application is
reported as degraded, which can hold up its next sync. No pod reads the value before step 3a, so party-service
starts and runs in `plaintext` as before.

Steps 3a and 3b must be two rollouts. During a canary old and new pods serve side by side. If the first pod that
encrypts arrives together with the settings that decrypt, the old pods cannot open its rows, and the Art. 15 export
answers 503 for those parties until a further rollout. After 3a every pod can read, so 3b can be aborted safely.
Before 3b the workload checks of runbook 0027 (*Verify the workload after bootstrap*) must have passed.

In step 3b the pod refuses to start if the address or the pepper is missing, so the rollout stops at the
canary and the pods from 3a keep serving. In `plaintext` the pod starts without them.

A missing gauge means that no backfill run has finished; it does not mean 0 rows. Before step 5, confirm the 0 in the
database: `SELECT count(*) FROM parties WHERE tax_id IS NOT NULL AND tax_id_verified_at IS NULL`.

## Alerts

| Alert | Meaning | What to do |
|---|---|---|
| `PartyTaxIdMismatch` (critical) | A stored ciphertext did not open for its own party, or the backfill found a ciphertext or index that does not match | Stop the rollout. See `mismatch` under *Backfill outcomes* |
| `PartyTaxIdEncryptionFailed` (warning) | The key service gave no usable answer to a write, an export or the backfill | Check OpenBao and the login of party-service. In `dual` the backfill seals the row later |

Both clear 30 minutes after the last failure, so before the next step read the counters too, not only the alerts:
`openbank_party_tax_id_seal_failed_total`, `openbank_party_tax_id_request_failed_total` and
`openbank_party_tax_id_backfill_rows_total`. A counter that has no series has not counted anything since the pod started.
`openbank_party_tax_id_request_failed_total` needs an image that contains it; deploy that image before step 3b.

## Rolling back

After step 3b, do not deploy an image from before `V32`. It does not know the new columns, so an erasure run by it
leaves the ciphertext and the blind index in place. If it did run, repeat every erasure from that time with a
current image.

- Steps 3b and 4: set the mode to `plaintext`. Every row still has its plaintext. Keep the address and the
  pepper set, so that the export can still open existing ciphertexts.
- Step 5: set the mode to `dual`. Rows created while it was `encrypted` have a ciphertext only, so the key
  must stay available. Do not drop the columns.
- Step 6 cannot be undone from the running database. The only source is the backup from step 4.

## Backfill outcomes

| `outcome` | Meaning | Action |
|---|---|---|
| `verified` | The ciphertext opened and equals the plaintext | none |
| `failed` | The key service was unreachable or denied the call | It stays on the list and is retried after the other rows |
| `changed_meanwhile` | The row changed after it was read, for example by an erasure | none |
| `mismatch` | A ciphertext does not open, or it or the index does not match the plaintext | Stop. Find out which pepper or key wrote it before going on |

The run refuses to start when the key does not tie a ciphertext to its party (`backfill refused` in the log). Only an explicit authentication failure
on the second party counts after the original party has opened the probe. A missing key, timeout,
unexpected HTTP 400 or unreadable response stops the run before the first write.

Each run goes on behind the last row of the previous one and starts over after the last row. After five failed rows in a row the run stops with `backfill run stopped`. A run that ended with an error does not refresh the heartbeat of `party-tax-id-backfill`.

Never delete the key or change the pepper: every ciphertext depends on the first and every index on the second.
