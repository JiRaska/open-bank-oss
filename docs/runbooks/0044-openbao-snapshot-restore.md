# Runbook 0044: OpenBao snapshots and the restore test

Related: #16898, ADR-0172, runbooks 0027 and 0038

OpenBao holds the Transit keys and the platform's secrets on one volume. A database backup does not contain them, so
a value encrypted with a lost key stays unreadable. A daily snapshot in a separate, locked bucket covers that.

| Part | Where |
|---|---|
| Job `vault/openbao-snapshot`, daily at 01:40 UTC | `openbank-infra/gitops/components/openbao/snapshot-job.yaml` |
| Bucket, lock and write-only role | `openbank-infra/aws/envs/sandbox-platform/openbao-snapshots.tf` |
| Login that can read a snapshot and nothing else | `openbank-infra/aws/envs/sandbox-openbao/snapshot.tf` |
| Alert `CronJobSuccessStale`: no success for 26 h, or never one | `prometheus-rules-jobs.yaml` |

Every object is locked for 35 days in governance mode and expires after that. S3 rounds these times up to midnight UTC
and deletes in the background, so an object is gone after about 38 days, sometimes later. Governance mode means that an
administrator with the bypass permission can still correct a mistake.

**Effect on erasure.** A key that is destroyed for an erasure stays in the snapshots taken before it, for about
38 days, sometimes longer. After any restore, repeat every key destruction made since that snapshot before the server is used.

## Switching it on (owner's decision)

1. Apply the bucket and its role from `sandbox-platform`. Check that the plan holds only the objects of
   `openbao-snapshots.tf`.
2. Apply the login from `sandbox-openbao` with the privileged identity (runbook 0027, *Bootstrap*).
3. With the job still suspended, start one trial run and look at the stored object, not only at the job:

   ```sh
   kubectl -n vault create job --from=cronjob/openbao-snapshot openbao-snapshot-first   # works while it is suspended
   kubectl -n vault logs job/openbao-snapshot-first -c store     # "stored raft/... (N bytes)"
   aws s3api head-object --bucket <bucket> --key <key> \
     --query '[ContentLength,ObjectLockMode,ObjectLockRetainUntilDate]'
   ```

   This first run also proves that the upload image has every tool the script uses. The size is the one in the log, the mode is `GOVERNANCE`, the date is 35 days ahead.
   If the run fails, read its logs and fix the cause before another run: a stored object stays locked for 35 days.
4. Only after a good trial run, remove `suspend: true` in a reviewed change. Argo CD applies it after the merge.
   A sync between 01:40 and 02:40 UTC starts that day's run at once. The alert fires when the last success turns
   26 hours old, so sync before the first 01:40 UTC after the trial run; otherwise it fires until the next run succeeds.
5. After the first scheduled run, check its object in the same way.

While the job is suspended the alert is silent on purpose: nothing is protected yet.

## What a restore needs

- a snapshot object, and an identity that may read the bucket (the job's own role cannot);
- **the same unseal key.** A copy restored with any other key stays sealed, and nothing in it can be read. A snapshot
  does not replace that key;
- an OpenBao server of the same version, with the seal plugin from `openbank-infra/gitops/apps/openbao.yaml`;
- **every audit device of the original, writable under the same path.** A copy that cannot open one of them stays sealed,
  although the restore command reports success;
- the time since the snapshot: secrets rotated, keys created and leases issued after it are missing.

## Restore test

**When:** once before step 5 of runbook 0038 ("encrypted only"), then every quarter, and after a change of the OpenBao
version or of the seal. **It runs only with the owner's go.**

**The copy must not reach any database, the cluster or the running OpenBao.** It holds live leases. When they expire,
the copy tries to revoke them, and with a network path it would remove database logins that services are using. It
needs to reach the key service of the unseal key only.

### 1. Prepare

Use a disposable Linux machine or VM outside the cluster network, with an encrypted disk. Install OpenBao and the seal
plugin first. The machine gets no cloud role of its own: export a short-lived session of the operator who may use the
unseal key (encrypt, decrypt, describe), and let it expire after the test.

**The control is an outbound rule that refuses everything except the key service.** Pin its address in `/etc/hosts`, so
that no DNS is needed, then close the network:

```sh
KEY_IP=<address of the key service>
nft add table inet restoretest
nft add chain inet restoretest out '{ type filter hook output priority 0; policy drop; }'
nft add rule inet restoretest out oifname lo accept
nft add rule inet restoretest out ct state established,related accept
nft add rule inet restoretest out ip daddr "$KEY_IP" tcp dport 443 accept
nft list chain inet restoretest out        # policy drop, and exactly these three accept rules
```

Then test it. The first line must connect, every other line must not. Take each database host and port from
`connection_url` in OpenBao's own database configuration, and test its IP address too: a name that does not resolve
proves nothing.

```sh
nc -z -w 5 "$KEY_IP" 443 && echo "key service reachable"
nc -z -w 5 <database IP address> <port> && echo "STOP: database reachable"
nc -z -w 5 <database host as configured> <port> && echo "STOP: database reachable"
nc -z -w 5 <running OpenBao IP address> 8203 && echo "STOP: OpenBao reachable"
```

**Run OpenBao directly on this machine, not in a container.** The rule covers the machine's own traffic only. Traffic
from a container is forwarded and would pass by it, while the tests above still look right.

Do not start the server while the policy is not `drop` or any line says `STOP`. Keep the rules until the machine is
destroyed.

### 2. Make a probe in the running server

The snapshot must contain the token that opens the probe, so mint it first, with the privileged identity. The policy
`openbao-restore-check` can use the party tax-id key and read the index secret, nothing else.

```sh
umask 077; T="$(mktemp -d)"
bao token create -orphan -no-default-policy -policy=openbao-restore-check -ttl=4h -format=json > "$T/token.json"
export BAO_TOKEN="$(jq -r .auth.client_token "$T/token.json")"
AAD="$(printf restore-test | base64)"
bao write -field=ciphertext transit/encrypt/party-tax-id \
  plaintext="$(printf restore-test-value | base64)" associated_data="$AAD" > "$T/probe"
bao kv get -mount=openbank -field=INDEX_PEPPER party-tax-id | sha256sum > "$T/index.sha256"
```

The probe is a made-up value. The index secret is only ever compared by its hash.

### 3. Take a snapshot and restore it

Start the job as above, and copy the new object and `$T` to the test machine. Start an empty server there with the same
seal settings and the same audit devices as the running server, and with a listener on `127.0.0.1` only. Copy the audit
settings from the running server's configuration and check that their directories exist and are writable. Then:

```sh
bao operator init -format=json > init.json         # keys of the empty server; worthless after the restore
BAO_TOKEN="$(jq -r .root_token init.json)" bao operator raft snapshot restore -force openbao.snap
bao status                                         # Sealed false
```

`-force` is needed because the snapshot comes from another server. **Never run it against the running OpenBao.**

### 4. Check

```sh
export BAO_TOKEN="$(jq -r .auth.client_token token.json)"
bao write -field=plaintext transit/decrypt/party-tax-id ciphertext="$(cat probe)" \
  associated_data="$(printf restore-test | base64)" | base64 -d     # restore-test-value
bao kv get -mount=openbank -field=INDEX_PEPPER party-tax-id | sha256sum | diff - index.sha256 && echo same
```

The test passes only if the server is unsealed, the probe opens and the hashes are the same. If it stays sealed, read the
server log: `failed to setup audit table` means a missing audit path, not a wrong key.

### 5. Clean up, also after a failed test

1. Revoke the probe token in the running server first, because it works there for up to four hours:
   `bao token revoke -accessor <accessor from token.json>`. Delete `$T`.
2. Stop the restored server and destroy the machine with its disk.
3. End the operator's cloud session.

The snapshot object stays until its lock ends.

Record the date, the snapshot's age and size, the time from start to `Sealed false`, and the result in
`docs/bcp/dr-test-log.md`. Do not record hashes, tokens or host names.

## The alert fires

| Where it stops | Look at |
|---|---|
| no job at all | the CronJob is suspended or missed its start |
| container `take` | OpenBao sealed or unreachable, or the role `openbao-snapshot` is missing |
| container `store` | the checksum of the file, then the bucket and the job's role |

Until a run succeeds, the newest snapshot gets older. Do not start step 5 of runbook 0038 while the alert is active.
