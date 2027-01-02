# Runbook 0027 — OpenBao access configuration as code

Status: Ready (bootstrap is owner-gated, one time)
Owner: Platform + Security
Related: #11707, #10896, runbook 0009

## Why

OpenBao's policies and auth roles used to exist only in the running cluster. Every change
needed a privileged token held by a human: a new policy, a new auth role, or a write to a KV
path the read-only SSO policy (`openbank-sso`) does not cover. Nothing recorded who changed
what, and no review happened before the change.

`openbank-infra/aws/envs/sandbox-openbao` declares them instead:

| Object | Purpose |
|---|---|
| policy `openbao-config-admin` | manage ACL policies and `auth/oidc/role/*`; **no** secret paths, no auth-method changes, no unseal/rekey/root |
| policy `openbank-sso-writer` | create/update/read on the realm-import DR blobs, `keycloak/*`, `delegation-disclosure-service`; create/update only on the dedicated `gitops-argocd-readonly` entry |
| oidc role `openbao-config-admin` | the operator's Keycloak SSO login; one subject; 15-minute token |
| oidc role `openbank-sso-writer` | same subject; 15-minute token with `openbank-sso-writer` |

The admin identity is the existing Keycloak `oidc` mount, not an `aws` auth method. OpenBao
does not ship cloud auth plugins (`sys/auth/aws` answers `plugin not found in the catalog`),
and Keycloak is already the operator's identity for OpenBao.

Secret **values** are never managed here, because they would land in state.

## Bootstrap (one time)

The `openbao-config-admin` OIDC role does not exist yet, so the first apply needs a token that
can write policies and OIDC roles:

```sh
cd openbank-infra/aws/envs/sandbox-openbao
kubectl -n vault port-forward svc/openbao-active 8200:8200 &
kubectl -n vault get secret openbao-tls -o jsonpath='{.data.ca\.crt}' | base64 -d > /tmp/openbao-ca.crt
export BAO_ADDR=https://127.0.0.1:8200 VAULT_ADDR=$BAO_ADDR BAO_CACERT=/tmp/openbao-ca.crt VAULT_CACERT=/tmp/openbao-ca.crt AWS_PROFILE=openbank
export TF_VAR_operator_subject=<your Keycloak user id>   # the `sub` claim, a UUID
bao login                                                # privileged identity; bao prompts
VAULT_TOKEN="$(bao print token)" tofu init
VAULT_TOKEN="$(bao print token)" tofu apply
```

Do not revoke the root token: it is the fallback when the SSO break-glass role is unusable.

## Every later change

```sh
cd openbank-infra/aws/envs/sandbox-openbao
kubectl -n vault port-forward svc/openbao-active 8200:8200 &
kubectl -n vault get secret openbao-tls -o jsonpath='{.data.ca\.crt}' | base64 -d > /tmp/openbao-ca.crt
export BAO_ADDR=https://127.0.0.1:8200 VAULT_ADDR=$BAO_ADDR BAO_CACERT=/tmp/openbao-ca.crt VAULT_CACERT=/tmp/openbao-ca.crt AWS_PROFILE=openbank TF_VAR_operator_subject=<uuid>
bao login -method=oidc role=openbao-config-admin         # browser SSO, 15-minute token
VAULT_TOKEN="$(bao print token)" tofu plan
VAULT_TOKEN="$(bao print token)" tofu apply
```

Nobody types an OpenBao token. The admin token comes from SSO and expires in 15 minutes.

**The admin cannot change itself.** The `openbao-config-admin` policy and OIDC role are read-only
to the admin token, so the token cannot widen its own grant. A change to either one is a
bootstrap-class change: review the PR, then apply with the privileged identity, as in Bootstrap.

The admin may also read, and only read, the policy and role of `openbao-breakglass` and of `posture-audit-reader`. `tofu plan` refreshes every object of the
stack, and the break-glass identity is refused its own policy and role, so without this read neither SSO login can plan the whole stack.

## MFA (#11797)

Every SSO login to OpenBao requires a second factor:

- **Keycloak.** The `openbao` client overrides its browser flow with `openbao-step-up` (password at LoA 1, OTP at LoA 2) and sets minimum ACR `mfa` (realm `acr.loa.map` `{"pwd":1,"mfa":2}`). The `acr` scope puts the claim in the ID token.
- **OpenBao.** `openbank-sso-writer` requires `acr = "mfa"`, so a Keycloak change that drops the step-up cannot silently hand out a writer token. The admin role gets the same claim as a bootstrap-class change.
- **First login after enabling:** Keycloak asks you to register an authenticator app (TOTP).
- **Rollback** (Keycloak bootstrap admin, recoverable at any time): clear the `openbao` client's `authenticationFlowBindingOverrides` and `minimum.acr.value`.
- **Gate.** `check-realm-template-importable.py` R10 fails a template whose flow override names no flow. Keycloak imports such an override cleanly and falls back to the realm flow, so without R10 a rebuild would lose MFA without a trace.

## Verify by effect

```sh
bao login -method=oidc role=openbao-config-admin
bao token capabilities sys/policies/acl/x                 # create, delete, list, read, update
bao token capabilities openbank/data/keycloak/anything    # deny — no secret access
bao token capabilities sys/auth/x                         # deny — cannot add auth methods
bao login -method=oidc role=openbank-sso-writer
bao token capabilities openbank/data/delegation-disclosure-service   # create, read, update
bao token capabilities openbank/data/some-other-service              # deny
```

`tofu plan` on a clean main must report no changes. Anything else means someone edited OpenBao
by hand. Reconcile it here, not there.

## Upgrading the server

The StatefulSet uses `updateStrategy: OnDelete`. An ArgoCD sync changes the spec, but the pod keeps
running the old binary until someone deletes it. That deletion is the controlled step.

1. **Snapshot first**, and check it: see *Take and check a snapshot* below.
2. **Merge, let ArgoCD sync, then roll:** `kubectl -n vault delete pod openbao-0`. KMS auto-unseal
   brings the new pod up unsealed. Expect a short outage for the single replica.
3. **Verify:** `bao status` must show the new `Version`, `Sealed false`, `Seal Type awskms`.
   Then run the checks under *Verify by effect* and `tofu plan` (no changes).
4. **If it goes wrong, roll forward.** Fix the configuration or move to a newer patch release. Do
   not swap the old binary back as a quick fix: see *Going back to an older version*.

### Take and check a snapshot

Use the TLS listener on **8203**. It answers before and after the restart that turns 8200 into TLS;
`https://127.0.0.1:8200` fails against a pod that still serves 8200 in plaintext.

```sh
umask 077
SNAPDIR="$(mktemp -d)"    # private directory, outside any git checkout
kubectl -n vault get secret openbao-tls -o jsonpath='{.data.ca\.crt}' | base64 -d > /tmp/openbao-ca.crt
kubectl -n vault port-forward svc/openbao 8203:8203 & PF=$!
sleep 3
export BAO_ADDR=https://127.0.0.1:8203 BAO_CACERT=/tmp/openbao-ca.crt
bao login -method=oidc role=openbao-config-admin
bao operator raft snapshot save "$SNAPDIR/openbao.snap" && echo saved
kill "$PF"
```

If the save returns 403, use the privileged identity from *Bootstrap*. Then check the file. `bao` has
no `inspect` command, but the snapshot is a gzipped tar that carries its own checksums:

```sh
test -s "$SNAPDIR/openbao.snap" && ls -l "$SNAPDIR/openbao.snap"   # not empty, mode -rw-------
mkdir "$SNAPDIR/check" && tar -xzf "$SNAPDIR/openbao.snap" -C "$SNAPDIR/check"
(cd "$SNAPDIR/check" && shasum -a 256 -c SHA256SUMS)               # state.bin: OK, meta.json: OK
rm -rf "$SNAPDIR/check"
```

Stop if any line fails. This proves the file is complete, not that a restore works; only a restore
into a separate test server proves that.

**Treat the snapshot as secret material.** It holds every secret, encrypted by the barrier, and only
the same KMS key can open it. Keep it in the private directory, off the cluster and out of any
repository, ticket or chat. When the rollout is verified and you no longer need a way back, remove
it: `rm -rf "$SNAPDIR"`.

### Going back to an older version

Upstream gives no backward-compatibility guarantee for the data store. Replacing the new binary with
the old one "will not cleanly downgrade OpenBao"; the data store has to be rolled back as well
([Upgrading OpenBao](https://openbao.org/docs/guides/upgrade/)). So reverting the version PR and
deleting the pod is not a safe rollback, even when the old binary happens to start.

`bao operator raft snapshot restore` needs a running, initialised, unsealed server
([raft commands](https://openbao.org/docs/commands/operator/raft/)). If the old binary cannot start
on the newer data, there is no server to restore into. A way back would then need a new, empty data
volume and a newly initialised server on the old version before the snapshot could be restored.
Upstream does not document that sequence for a single node with KMS auto-unseal, and it has not been
tested here. Everything written after the snapshot would be lost, including rotated credentials.

**Roll forward is therefore the default.** Treat a downgrade as a separate recovery operation: rehearse
it on a separate test server first, keep the existing data volume untouched, and get the owner's
decision before starting.

**Since 2.7 the `awskms` seal is not built in.** It is the `plugin "kms" "awskms"` stanza in
`gitops/apps/openbao.yaml`. Without that stanza the server exits at startup with
`unknown wrapper: awskms` and stays sealed. The plugin binary is downloaded once into
`/openbao/data/plugins` on the PVC. Every later start reuses that copy.

## Product IR signing (ADR-0352)

Product-catalog signs an IR-bearing revision's canonical hash with the OpenBao Transit key
`product-ir-publish`; billing, interest, account and lending verify it. This stack owns the key and the access to
it (`product-ir-signing.tf`):

| Object | Kind | Grant |
|---|---|---|
| `transit/keys/product-ir-publish` | Transit key, `ed25519` | not exportable, no plaintext backup, deletion disallowed |
| `transit/keys/product-ir-publish-v2` | Transit key, `ed25519` (ADR-0403 D5: the fresh classical key of the dual format, the dual-required key marker) | as above |
| `transit/keys/product-ir-publish-ml-dsa` | Transit key, `mldsa-87` (OpenBao 2.7.0+; ADR-0403 D5 ML-DSA-87 half) | as above; verified locally against a configured public key, so no verify grant |
| `product-ir-sign` | policy | `update` on `transit/sign/` for the three keys above only |
| `product-ir-verify` | policy | `update` on `transit/verify/product-ir-publish` and `transit/verify/product-ir-publish-v2` only |
| `product-catalog-ir-signing` | kubernetes-auth role | SA `accounts/product-catalog` → `product-ir-sign`, 10 min |
| `billing-ir-verify` | kubernetes-auth role | SA `billing/billing-service` → `product-ir-verify`, 10 min |
| `interest-ir-verify` | kubernetes-auth role | SA `interest/interest-service` → `product-ir-verify`, 10 min |
| `account-ir-verify` | kubernetes-auth role | SA `accounts/account-service` → `product-ir-verify`, 10 min |
| `lending-ir-verify` | kubernetes-auth role | SA `lending/lending-service` → `product-ir-verify`, 10 min |

No workload can create, rotate, export or delete the key. A consumer cannot sign.

**Transport.** The services' OpenBao client refuses `http://`, so they talk to the second,
TLS-only listener on **8203** (`gitops/apps/openbao.yaml`). Its certificate is
`gitops/components/openbao/openbao-tls.yaml`, issued by the fleet's private ClusterIssuer
`openbank-ca`. Each service trusts only that CA for this leg
(`*_OPENBAO_CA_FILE` → a mounted `ca.crt`). Since #18710 every in-cluster client — ESO's two
ClusterSecretStores, the rotation and PKI CronJobs, document-service, card-issuance and admin-ui —
uses 8203 as well, and since #18710 phase 2 the 8200 listener is TLS too (see *TLS listeners*
below). The StatefulSet is `OnDelete`: a listener change exists only after the
controlled pod restart (see *Upgrading the server*). Confirm the certificate is issued first:
`kubectl -n vault get certificate openbao-tls` must be `Ready=True`. Otherwise the restarted pod
waits in `ContainerCreating` for the Secret.

**The `transit` mount is not in the stack.** It may already exist, and a mount managed here would
be destroyed with the stack. Enable it idempotently before the plan:
`bao secrets enable -path=transit transit` (an "already in use" answer is fine).

**First apply is bootstrap-class.** The change widens `openbao-config-admin.hcl` with these named
paths (two policies, the keys and their config, and the kubernetes-auth roles). The admin token cannot
widen itself, so apply this one with the privileged identity, as in *Bootstrap*. Later changes to
these objects go through the normal SSO flow.

**Verify by effect** (privileged or admin token):

```sh
bao write -field=signature transit/sign/product-ir-publish input="$(printf probe | base64)"  # vault:v1:...
bao write -field=valid transit/verify/product-ir-publish input="$(printf probe | base64)" signature=<above>  # true
bao token capabilities "$(bao token create -policy=product-ir-verify -ttl=2m -field=token)" transit/sign/product-ir-publish  # deny
bao token capabilities transit/sign/product-ir-publish   # as openbao-config-admin: deny
bao write -field=signature transit/sign/product-ir-publish-ml-dsa input="$(printf probe | base64)"  # vault:v1:<base64 of 4627 bytes>
bao read -field=keys transit/keys/product-ir-publish-ml-dsa   # public_key (raw, base64) for openbank.catalog.ir-signing.ml-dsa.public-key
curl --cacert <openbank-ca ca.crt> --resolve openbao.vault.svc:8203:127.0.0.1 https://openbao.vault.svc:8203/v1/sys/health  # via port-forward 8203
```

**Turning signing on is a separate change.** This provisioning leaves every mode at `disabled`.
Then set `CATALOG_IR_SIGNING_MODE=openbao` first and the consumers'
`*_PRODUCT_SHADOW_VERIFICATION_MODE=openbao` after, each in its own PR. Apply and verify
the Account role before promoting the Account rollout. Account uses the `openbank-ca` root
already mounted for its internal TLS listener. The opening decision stays in shadow while
`openbank_product_shadow_compared_total{consumer="account"}` and the corresponding divergence
and non-comparable counters establish evidence for ADR-0352 §9.

## Party tax-id key (#16898)

Party-service seals `parties.tax_id` with the OpenBao Transit key `party-tax-id`. This stack owns the key and the
access to it (`party-tax-id.tf`). The rollout of the encryption itself is a separate runbook, `0038`.

| Object | Kind | Grant |
|---|---|---|
| `transit/keys/party-tax-id` | Transit key, `aes256-gcm96` | not exportable, no plaintext backup, deletion disallowed |
| `party-tax-id` | policy | `update` on `transit/encrypt/party-tax-id` and `transit/decrypt/party-tax-id` only |
| `party-tax-id` | kubernetes-auth role | SA `party/party-service` → `party-tax-id`, 10 min |

The workload cannot create, rotate, rewrap, export or delete the key. The index pepper is not in this stack,
because its value would land in state.

**Order.** The service account change starts a canary as soon as it is synced. Read the live party application first:
with automated sync on, the merge starts it; while automated sync is paused, nothing happens until an operator syncs.
Wait for promotion and retirement of the previous revision. Check the stable pod uses `party/party-service`,
storage is still `plaintext`, and the backfill is off. Only the application container should mount the
read-only projection at `/var/run/secrets/kubernetes.io/serviceaccount`. Its `token` file rotates in place.
The projection uses the API server's default audience for the existing Kubernetes auth configuration.
Confirm the expected audience before bootstrap. Stop if the identity, audience or mounts differ.

**First apply is bootstrap-class.** The change widens `openbao-config-admin.hcl` with these named paths, and the
admin token cannot widen itself. Apply it with the privileged identity, as in *Bootstrap*. Enable the `transit` mount
first if it does not exist (see *Product IR signing*). The plan must show one key, one policy, one role and the
changed admin policy, and nothing destroyed.

**Verify the workload after bootstrap.** The plaintext service makes no login attempt. Have an operator
use an approved in-workload check with synthetic data before changing modes. If the check is unavailable,
keep the rollout on hold. Keep credentials inside the workload and record only pass or fail for each check.

- Check the key type and the export, backup and deletion settings against the table above.
- Check the application's Kubernetes login with its mounted identity and the `party-tax-id` role.
  Confirm the returned policy and a lease of at most ten minutes. The namespace's default identity
  must receive an explicit authorization denial for that role.
- Check the effective permissions of the workload session. Expect `update` only for
  `transit/encrypt/party-tax-id` and `transit/decrypt/party-tax-id`. Expect denial on the key,
  key configuration, rotation, rewrap, export and decryption under a different key.
- Confirm a round trip with the original party's associated data and an explicit authentication
  failure with another party's associated data. An unavailable service, a missing key, a denied
  request or an unrecognized response leaves the check inconclusive. Repeat the positive control
  after the refusal and after the projected token rotates.

Keep the storage mode and backfill unchanged until these checks pass. Follow runbook 0038 for the
separate rollout decision.

**Removing it.** Revert the policy and the role only while no environment has run in `dual` or `encrypted`. Never
remove the key: every sealed tax id depends on it.

## TLS listeners (#18710 phase 2)

Both API listeners are TLS: **8200** (the chart's default port, also `BAO_ADDR` inside the pod)
and **8203**. They serve the same certificate, Secret `vault/openbao-tls` (90 days, renewed 30
days before expiry), with `tls_min_version = "tls13"` and
`tls_key_exchange_preferences = ["X25519MLKEM768", "X25519", "CurveP256"]`. Every client is Go,
Java 25 or Node 22, so TLS 1.3 costs no client. `global.tlsDisable: false` moves
`BAO_ADDR`/`BAO_API_ADDR` and the Service port names (`https`, `https-rep`) to TLS. The readiness
probe follows `BAO_ADDR`; it runs `bao status -tls-skip-verify`, so it does not check the
certificate. No liveness probe is configured. The cluster port 8201 always was TLS and is unchanged; so are raft storage and KMS unseal.
Inside the pod `BAO_CACERT=/openbao/tls/ca.crt` is set, so `kubectl exec openbao-0 -- bao status`
verifies the listener against its issuer (the cert carries `localhost` and `127.0.0.1` SANs).

The local `docker-compose` dev server stays `http://127.0.0.1:8200`: it is `-dev` mode on the
developer's machine, never crosses a network, and holds no real secret (the `openbao-tls-only`
gate scopes localhost out on purpose).

**Certificate reload.** OpenBao reads the listener cert only at start and on `SIGHUP`. The
`tls-reloader` sidecar in `openbao-0` hashes the mounted cert every 60 s and sends `SIGHUP` to
`bao` when cert-manager renews it, so no restart is needed for a renewal. It logs every reload
(`kubectl -n vault logs openbao-0 -c tls-reloader`). The served cert is measured independently:
the `openbao-served-cert` blackbox Probe reads `probe_ssl_earliest_cert_expiry` from both
listeners, and `prometheus-rules-openbao-tls.yaml` alerts when it is inside 21 days
(`OpenBaoServedCertExpiring`), inside 7 days (`...Critical`), older than the Secret's cert
(`OpenBaoServedCertStale`), unreachable, or absent.

**Manual reload** (when an alert fires and the sidecar did not act):

```sh
kubectl -n vault exec openbao-0 -c openbao -- pkill -HUP -o -x bao
kubectl -n vault logs openbao-0 -c openbao --since=2m | grep -i -E 'reload|certificate'
```

**One restart can apply two changes.** OpenBao 2.7.3 (#19196) merged before this change, and the
StatefulSet is `OnDelete`. If `openbao-0` has not been restarted since #19196 synced, the single
restart below applies both the 2.7.1 → 2.7.3 upgrade and TLS on 8200. Check what runs now with
`kubectl -n vault exec openbao-0 -c openbao -- bao version`. If you want to tell a version problem
from a TLS problem, restart once on 2.7.3 before merging phase 2.

The upstream 2.7.2 and 2.7.3 release notes list no raft storage format change, no migration step
and no change to the `awskms` seal or its plugin, which stays at its pinned digest. Two entries are
worth knowing: auth mounts *created* on 2.7.3 get case-sensitive aliases by default, and raft
snapshot save/restore no longer fails silently when redirected to the active node.

**Rollout of phase 2** (one controlled restart; the StatefulSet is `OnDelete`):

1. Before merging: `kubectl -n vault get certificate openbao-tls` is `Ready=True`, and no
   workload addresses `:8200` (`kubectl get pods,cronjobs -A -o yaml | grep -c 'vault.svc:8200'`
   is 0; phase 1 already moved them to 8203).
2. Take a raft snapshot and check it (*Take and check a snapshot* above). It goes through 8203, so it
   works while 8200 is still plaintext. After ArgoCD syncs `openbao` (the pod spec changes, the
   running pod does not), restart it: `kubectl -n vault delete pod openbao-0`. KMS auto-unseal
   brings it back unsealed; ESO and the services retry through the short gap.
3. Verify, with a new port-forward:

```sh
kubectl -n vault get secret openbao-tls -o jsonpath='{.data.ca\.crt}' | base64 -d > /tmp/openbao-ca.crt
kubectl -n vault get pod openbao-0                       # 2/2 Running, Ready
kubectl -n vault exec openbao-0 -c openbao -- bao status  # Version 2.7.3, Sealed false, over https with CA verify
kubectl -n vault logs openbao-0 -c tls-reloader | head -1  # "tls-reloader: watching ..."
kubectl -n vault port-forward svc/openbao 8200:8200 8203:8203 &
for p in 8200 8203; do
  openssl s_client -connect 127.0.0.1:$p -CAfile /tmp/openbao-ca.crt -tls1_3 </dev/null 2>/dev/null \
    | grep -E 'Verify return code|Protocol|Negotiated|group'
  curl -sS --cacert /tmp/openbao-ca.crt https://127.0.0.1:$p/v1/sys/health
done
curl -sS http://127.0.0.1:8200/v1/sys/health   # must FAIL: plaintext is gone (client sent HTTP to an HTTPS server)
openssl s_client -connect 127.0.0.1:8200 -tls1_2 </dev/null   # must FAIL: TLS 1.2 refused
kubectl get clustersecretstore                           # all Ready
```

   Within one probe interval (5 min) `probe_ssl_earliest_cert_expiry{job="openbao-served-cert"}`
   has two series, one per listener.
4. Reload drill (optional, proves the sidecar by effect): `cmctl renew -n vault openbao-tls`,
   wait for the Secret to change, then within ~2 minutes (kubelet Secret sync + 60 s poll) the
   sidecar logs `sent SIGHUP` and the served `notAfter` (the `openssl s_client` above with
   `| openssl x509 -noout -enddate`) matches the Secret's.

**Rollback.** Revert the phase 2 PR; ArgoCD restores the plaintext 8200 listener and removes the
`tls-reloader` sidecar; then `kubectl -n vault delete pod openbao-0`. **The version does not roll
back:** the server image comes from #19196, so the pod comes back on 2.7.3. That is intended: the TLS
rollback changes configuration only and leaves the data alone. Do not revert #19196 with it; see
*Going back to an older version*. Without the sidecar a renewed certificate again needs a manual
reload, and 8203 keeps serving it. No in-cluster client uses 8200 since phase 1, so the TLS rollback
affects only operator port-forwards (use `http://` again). The gate `openbao-tls-only` fails on the
reverted listener; a rollback that must stay is new declared debt in `KNOWN_PLAINTEXT_LISTENERS`,
not a silent change.

## Break-glass and root-token rotation

**Break-glass through SSO.** The `openbao-breakglass` OIDC role is root-equivalent and is
the first thing to reach for when a bootstrap-class change is needed:

```sh
bao login -method=oidc role=openbao-breakglass     # MFA required; 15-minute token
VAULT_TOKEN="$(bao print token)" tofu apply
```

It is bound to one Keycloak subject and requires `acr=mfa` on both sides.

**Root-token rotation.** OpenBao 2.5.3+ disables the unauthenticated generate-root endpoints
by default, so generating a root token from the recovery key takes these steps (the in-cluster port-forward
tunnels through the API server, so the key never crosses the pod network in cleartext):

1. A gitops PR sets `disable_unauthed_generate_root_endpoints = false` on the 8200 listener;
   restart `openbao-0` after it syncs.
2. Generate a root token with the recovery key from the break-glass secret
   (`bao operator generate-root -init`, then `-nonce=<nonce> -` with the key on STDIN, never as
   an argument or environment variable, then `-decode`). Store the token in the break-glass
   secret; do not revoke it.
3. Before closing the window: `bao login -method=oidc role=openbao-breakglass` and a policy read
   must succeed, so the SSO path is proven while a fallback still exists.
4. A second PR sets the option back to `true`; restart again, then check that
   `GET /v1/sys/generate-root/attempt` is refused (an unknown option would be ignored silently).

A script must never revoke the root token. Revoke only the short-lived tokens it minted itself.

## What this does NOT cover

- The `oidc` mount itself, the `openbank-sso` policy and the ESO/Kubernetes auth roles are
  not yet in the stack. Adopt them with `import` blocks the same way, one PR each.
- There is no CI plan yet. OpenBao has no ingress, and a hosted runner cannot reach it. A
  scheduled in-cluster drift check is the follow-up.
