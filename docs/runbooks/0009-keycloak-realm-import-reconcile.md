# Runbook 0009 — Reconcile the Keycloak realm-import artifact to the committed template

Status: Ready (procedure written and measured; the Vault write itself is owner-gated)
Owner: Platform + Security
Related: #3246 (this measurement), #2540 (roles: repo 14 / Vault 4 / live 14),
#3244 (role assignments), ADR-0065 (the two-realm import), runbook 0005
(Vault → OpenBao / External Secrets).

## Why

Keycloak reads its realm JSON from the Secrets `keycloak-realm-import` and
`keycloak-customers-realm-import`, which External Secrets fills from Vault KV
(`openbank-infra/gitops/components/external-secrets/es-keycloak-realm-import.yaml`).
**The committed `realm-template.json` feeds nothing.** `--import-realm` also runs
on cold start only, so the artifact has had no effect since each realm first came
up — which is why the two could drift for months with ArgoCD `Synced/Healthy` and
every gate green.

Measured 2026-08-03 on the sandbox, all three layers, both realms:

| realm | artifact | roles | clients | users |
|---|---|---|---|---|
| `openbank` | repo template | 14 | 10 | 6 |
| `openbank` | import Secret | **4** | **2** | **1** |
| `openbank` | live realm | 14 | 10 | 4 (+2 service accounts) |
| `openbank-customers` | repo template | 2 | 3 | 0 |
| `openbank-customers` | import Secret | **1** | **1** | 0 |
| `openbank-customers` | live realm | 2 | 3 | 0 |

The live `/users` endpoint never returns service accounts, which is why `openbank`
reads 4 there against the template's 6; the two `service-account-*` entries the
template declares exist live and hold their mappings.

The shape that decides the direction: **the import artifact is a strict ancestor of
the template, not a divergent fork.** Every name in it is also in the template, in
both realms, in all three dimensions — `importedNotDeclared` is empty everywhere.
So converging Vault to the repo drops nothing that exists today, while the reverse
(scoping the enforced `rolesallowed-realm-parity` gate down to the import artifact)
would make the gate honest about a 4-role blob and immediately fail ten roles' worth
of `@RolesAllowed` sites the running system serves correctly.

**Nothing is broken today. This is disaster-recovery preparation.** A green-field
rebuild — new cluster, deleted realm, deliberate re-import into an empty DB — would
produce a realm with 4 roles and 2 clients, so every `@RolesAllowed` naming one of
the ten missing roles would match nothing and eight clients (ArgoCD, Grafana and
OpenBao SSO, the customer edge's own M2M identity, `openbank-mcp-service`) would not
exist. A DB restore is safe: `keycloak-db` has a barman S3 backup, and the realm
survives in it.

## Blast radius

- Writes: two Vault KV properties. Nothing in the live realm changes.
- Propagation: External Secrets refreshes hourly (`refreshInterval: 1h`), so both
  Secrets update within the hour. Keycloak does **not** re-read them — no restart,
  no rollout, no session impact. That is the point: the change is inert until a
  cold start, which is precisely the event it exists for.
- Not in scope: the live realm, `kcadm`, any role or client creation.

## Pre-flight

1. **Confirm the current gap is still what this runbook describes.** The detector
   shipped with #3246 prints it, and running it is cheaper than re-deriving it:

   ```sh
   kubectl -n iam get secret keycloak-realm-import \
     -o jsonpath='{.data.openbank-realm\.json}' | base64 -d > /tmp/ob-realm.json
   kubectl -n iam get secret keycloak-customers-realm-import \
     -o jsonpath='{.data.openbank-customers-realm\.json}' | base64 -d > /tmp/ob-customers.json
   python3 .github/scripts/check-realm-import-parity.py \
     --import openbank=/tmp/ob-realm.json \
     --import openbank-customers=/tmp/ob-customers.json
   ```

   Exit 0 with a non-empty `declaredNotImported/*` = the measured baseline, proceed.
   Exit 1 = something moved since; read the findings before writing anything.

2. **Read the committed templates, and know they carry placeholders.** Every client
   secret and user password in `realm-template.json` is a `__PLACEHOLDER__` token
   (this is asserted by `check_realm_import_parity_test.py` and must stay true — the
   repo is public). The substitution below must never be committed, echoed, or left
   on disk — see the script in step 4, which enforces this rather than relying on
   the operator remembering it.

3. **Collect the real values from the live realm, not from memory.** For each client
   the template declares, the live secret is the authority:

   ```sh
   # per client, from a trusted shell with a bootstrap admin token
   # GET /admin/realms/openbank/clients/<id>/client-secret
   ```

   A client whose secret is also held in a Vault KV entry that a service reads
   (`es-*-oidc.yaml`) must use the SAME value, or the cold-started realm issues a
   secret the service does not present.

   A client with `publicClient: true` needs no secret. A confidential client declared
   without one gets a random secret on import.

4. **Render and verify against a LOCAL Keycloak before writing anything to
   Vault — use `openbank-infra/scripts/render-verify-keycloak-realm-import.sh`,
   not a hand-run `docker` command.** Import runs on cold start only, so a
   malformed template ships silently and is discovered by the rebuild it was meant
   to survive; the realm-JSON shapes are version-specific traps (authorization
   policies want `config` maps; a scope permission is `type: "scope"`; the
   `token-exchange` scope must be declared before a permission references it; a
   client description over 255 chars fails the whole import). The script exists
   because those traps, and "don't leave the substituted file on disk," are easy to
   get right once and easy to skip under time pressure the next time:

   ```sh
   # With no env set, each run refuses and names every variable it needs.
   ./openbank-infra/scripts/render-verify-keycloak-realm-import.sh openbank
   ./openbank-infra/scripts/render-verify-keycloak-realm-import.sh openbank-customers
   ```

   It fails closed: any placeholder without an env var stops the run before
   anything is written to disk, and the rendered file is a mode-600 temp file
   removed by a trap that fires on every exit path (success, failure, or Ctrl-C) —
   never a file you have to remember to delete. Supply values raw; the script
   escapes them, so a value that is itself JSON is safe. It boots the deployed image
   named in `keycloak.yaml` (log in to its registry first, or set
   `KEYCLOAK_TEST_IMAGE`) because `openbank-customers` names a provider only our
   image carries; the public image, its fallback, fails that realm. It runs the
   rendered file there and reports PASS only on `KC-SERVICES0032: Import finished
   successfully` with zero `ERROR` lines. What it does **not** replace: minting a
   token and inspecting the JWT's roles by hand for at least one client per realm —
   an import that "succeeds" with a dropped role block prints nothing useful, and
   only a real token proves the role block survived. (Verified this way for both
   realms while preparing this runbook update — see the PR that landed the script.)

## Procedure (owner-gated — a Vault write, not a PR)

Run from a trusted shell. Use the step-4 script with `--out` to produce a verified
(boot-tested) render and keep it only as long as the write needs it — that is the
one deliberate exception to "never leave the substituted file on disk," and the
script still refuses to hand you a file that skipped the boot test (see
`OutFlagRefusedWithoutBootVerification` in
`render_verify_keycloak_realm_import_test.py`).

```sh
# 1. openbank realm — render, boot-verify, and keep the render just long enough
#    to write it (re-supply the same env vars as the pre-flight step above)
./openbank-infra/scripts/render-verify-keycloak-realm-import.sh \
  --out /tmp/ob-realm-verified.json openbank
vault kv put openbank/keycloak-realm-import \
  openbank-realm.json=@/tmp/ob-realm-verified.json
shred -u /tmp/ob-realm-verified.json 2>/dev/null; rm -f /tmp/ob-realm-verified.json

# 2. openbank-customers realm. The KV key and property are declared in
#    es-keycloak-customers-realm.yaml (`keycloak-customers-realm-import` /
#    `openbank-customers-realm.json`); re-read them before writing, and note the
#    ClusterSecretStore's mount path prefixes the key. The property name IS the
#    mounted filename and Keycloak scans the directory for *.json.
./openbank-infra/scripts/render-verify-keycloak-realm-import.sh \
  --out /tmp/ob-customers-verified.json openbank-customers
vault kv put openbank/keycloak-customers-realm-import \
  openbank-customers-realm.json=@/tmp/ob-customers-verified.json
shred -u /tmp/ob-customers-verified.json 2>/dev/null; rm -f /tmp/ob-customers-verified.json
```

> The `vault kv put` recipe in
> `openbank-infra/gitops/components/external-secrets/README.md` reads the LIVE
> Secret back and writes it to Vault. That round-trip is what has kept the stale
> ancestor alive: it can only ever re-store what is already there. Use this runbook
> for the realm-import entries instead.

## Verify

```sh
# ESO should re-sync within the hour; force it if you do not want to wait.
kubectl -n iam annotate externalsecret keycloak-realm-import \
  force-sync="$(date +%s)" --overwrite
kubectl -n iam get externalsecret keycloak-realm-import \
  -o jsonpath='{.status.conditions}'
```

Then re-run the pre-flight comparison. It must now go **red** with a "the import
artifact now carries ..." finding for every reconciled name — that is the check
telling you the artifact has moved off its recorded baseline, not a regression.
(Measured 2026-08-13 against the rendered templates: 27 such findings across both
realms.)

## Close-out (a PR, and it is required)

**Delete** the two realm entries from `IMPORT_BASELINE` in
`.github/scripts/check-realm-import-parity.py` — do not merely empty their dimension
sets. `IMPORT_BASELINE` records what the artifact *carries*, so an entry with empty
sets asserts an empty artifact; an absent entry is what means "no known gap, hold
this realm to full parity".

Until that PR lands, the `keycloak-realm-drift` CronJob fails nightly and
`KubeJobFailed` fires. The failure is deliberate: a baseline that survives its own
reconcile is a gate that is green about nothing, and the only way anyone learns the
write happened is for the detector to say so.

With both entries gone, the next role, client or user added to a template and not
propagated to Vault is red on the following night's run — which is the property this
whole exercise buys, and the thing neither of the two older comparisons can provide.

## Per-service M2M client — adding one to the LIVE realm (#10486)

A new confidential client in `realm-template.json` reaches **nothing** that runs: the template
feeds no import (see Why), and `--import-realm` would skip an existing realm anyway. So each
per-service client from #10486 (first: `openbank-interest`) is created in the live realm by the
owner, with its secret generated **by Keycloak** and moved into Vault **without being printed**.
Do this BEFORE the PR that consumes it syncs: the consumer's env ref is `optional: false`, so an
unseeded entry holds the new pod in `CreateContainerConfigError`.

Trusted shell, owner's own admin login (`kcadm.sh config credentials ...` inside the pod). Values
below are for `openbank-interest`; the client representation is the template's own entry.

```sh
NS=iam; POD=$(kubectl -n $NS get pod -l app.kubernetes.io/name=keycloak -o name | head -1)
KC="kubectl -n $NS exec -i $POD -- /opt/keycloak/bin/kcadm.sh"
# 1. create the client from the committed template entry, WITHOUT its placeholder secret —
#    Keycloak then generates one server-side.
jq '.clients[] | select(.clientId=="openbank-interest") | del(.secret)' \
  openbank-infra/gitops/components/keycloak/realm-template.json \
  | $KC create clients -r openbank -f -
ID=$($KC get clients -r openbank -q clientId=openbank-interest --fields id --format csv --noquotes)
# 2. the ONLY role its service account gets (template: realmRoles [ROLE_API])
$KC add-roles -r openbank --uusername service-account-openbank-interest --rolename ROLE_API
# 3. secret Keycloak -> Vault KV through a pipe; it never reaches the terminal or a file.
#    `client_secret=-` reads the value from stdin. KV layout is ADR-0099's keycloak/<service>.
$KC get clients/$ID/client-secret -r openbank | jq -r .value \
  | bao kv put openbank/keycloak/interest-service client_id="$ID" client_secret=-
```

Verify without revealing: `$KC get users -r openbank -q username=service-account-openbank-interest`
then `.../role-mappings/realm` lists exactly `ROLE_API` (plus `default-roles-openbank`);
`kubectl -n interest annotate externalsecret interest-service-ledger-oidc force-sync="$(date +%s)" --overwrite`
and `kubectl -n interest get externalsecret interest-service-ledger-oidc` reports `SecretSynced`.
The DR copy (the realm-import blob) picks the client up at the next reconcile above — pass the
SAME value as `INTEREST_CLIENT_SECRET` to the render script, read from `keycloak/interest-service`.

### Batch 1 (money-path writers)

Six more clients follow the identical recipe, one per caller, each consumed by a named
oidc-client `m2m` in that service. The owner provisions them in one pass with a generic,
idempotent script kept outside this repo (it drives `kcadm` and `bao` with the owner's own
credentials, so it is not a tracked artefact); it reads the client list from the committed
template, skips a client or KV entry that already exists unless told to overwrite, moves each
secret with `jq -j` (no trailing newline), and verifies the stored length equals Keycloak's and
that each service account holds exactly `ROLE_API`. Same ordering rule as above: provision
BEFORE the consuming PR syncs.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-account` | `keycloak/account-service` | `account-service-m2m-oidc` (accounts) | `ACCOUNT_CLIENT_SECRET` |
| `openbank-sdd` | `keycloak/sdd-service` | `sdd-service-m2m-oidc` (sdd) | `SDD_CLIENT_SECRET` |
| `openbank-standing-order` | `keycloak/standing-order-service` | `standing-order-m2m-oidc` (payments) | `STANDING_ORDER_CLIENT_SECRET` |
| `openbank-sepa-payment` | `keycloak/sepa-payment` | `sepa-payment-m2m-oidc` (payments) | `SEPA_PAYMENT_CLIENT_SECRET` |
| `openbank-lending` | `keycloak/lending-service` | `lending-service-m2m-oidc` (lending) | `LENDING_CLIENT_SECRET` |
| `openbank-clearing` | `keycloak/clearing-service` | `clearing-service-m2m-oidc` (payments) | `CLEARING_CLIENT_SECRET` |

Two traps already paid for on the interest client, both silent: a client created WITHOUT the
`profile` scope issues tokens with no `preferred_username`, so the principal id falls back to the
subject UUID and every identity-gated rego rule simply never matches (a 403, not an error); and
a secret piped with `jq -r` carries a trailing newline into Vault, which Keycloak then rejects as
a different secret (`unauthorized_client`). `jq -j`, then compare lengths.

### Batch 2 (money-path writers, continued)

Same recipe, same script, five more clients — all consumed in the `payments` namespace by the
named oidc-client `m2m`. interest-service's remittance leg needs no new client: it reuses the
existing `openbank-interest` (named oidc-client `ledger`), so nothing is provisioned for it.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-domestic-payment` | `keycloak/domestic-payment` | `domestic-payment-m2m-oidc` (payments) | `DOMESTIC_PAYMENT_CLIENT_SECRET` |
| `openbank-sepa-instant` | `keycloak/sepa-instant` | `sepa-instant-m2m-oidc` (payments) | `SEPA_INSTANT_CLIENT_SECRET` |
| `openbank-swift` | `keycloak/swift-service` | `swift-service-m2m-oidc` (payments) | `SWIFT_CLIENT_SECRET` |
| `openbank-transaction` | `keycloak/transaction-service` | `transaction-service-m2m-oidc` (payments) | `TRANSACTION_CLIENT_SECRET` |
| `openbank-settlement` | `keycloak/settlement-service` | `settlement-service-m2m-oidc` (payments) | `SETTLEMENT_CLIENT_SECRET` |

### Batch 3 (the remaining writers)

Same recipe, same script, two more clients. domestic-payment, sepa-payment and sepa-instant move
their AML case open onto the `m2m` client they already have, so nothing is provisioned for them.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-fx` | `keycloak/fx-service` | `fx-service-m2m-oidc` (fx) | `FX_CLIENT_SECRET` |
| `openbank-kyb` | `keycloak/kyb-service` | `kyb-service-m2m-oidc` (kyb) | `KYB_CLIENT_SECRET` |

### Batch 5 (account and transaction reads)

Same recipe, same script, four more clients. interest-service and lending-service move their account
reads onto the named client they already have (`ledger` and `m2m`), so nothing is provisioned for them.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-analytics-sink` | `keycloak/analytics-sink` | `analytics-sink-m2m-oidc` (analytics) | `ANALYTICS_SINK_CLIENT_SECRET` |
| `openbank-billing` | `keycloak/billing-service` | `billing-service-m2m-oidc` (billing) | `BILLING_CLIENT_SECRET` |
| `openbank-document` | `keycloak/document-service` | `document-service-m2m-oidc` (documents) | `DOCUMENT_CLIENT_SECRET` |
| `openbank-party` | `keycloak/party-service` | `party-service-m2m-oidc` (party) | `PARTY_CLIENT_SECRET` |

### Batch 6 (RBAC-only reads: credit profile, incentive offer, pid party, cards)

Same recipe, same script, three more clients. lending-service and party-service move their reads onto
the named `m2m` client they already have, so nothing is provisioned for them.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-copilot` | `keycloak/copilot-service` | `copilot-service-m2m-oidc` (platform) | `COPILOT_CLIENT_SECRET` |
| `openbank-campaign` | `keycloak/campaign-service` | `campaign-service-m2m-oidc` (campaign) | `CAMPAIGN_CLIENT_SECRET` |
| `openbank-delegation` | `keycloak/delegation-service` | `delegation-service-m2m-oidc` (delegation) | `DELEGATION_CLIENT_SECRET` |

analytics-sink and incentive-service run no OPA sidecar, so their endpoints admit the named callers
through a Kotlin named-caller check rather than an `@Authorize` rule.

### Batch 7 (AI-agent reads and the statement search)

Same recipe, same script, three more clients.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-agent` | `keycloak/agent-service` | `agent-service-m2m-oidc` (platform) | `AGENT_CLIENT_SECRET` |
| `openbank-mcp` | `keycloak/mcp-service` | `mcp-service-m2m-oidc` (platform) | `MCP_CLIENT_SECRET` |
| `openbank-statement` | `keycloak/statement-service` | `statement-service-m2m-oidc` (statements) | `STATEMENT_CLIENT_SECRET` |

The two AI-agent identities are granted only what an `agents.yaml` charter can already reach. An agent
tool whose capability no charter holds (agent-service's interest tools, mcp-service's payment
confirmation) moves to the agent's identity with **no** upstream grant, so it stays denied end to end.
If a charter later gains that capability, add the upstream read rule in the same change;
`AgentMachineGrantCharterAlignmentTest` and `McpMachineGrantCharterAlignmentTest` fail until you do.

### PSD2 account information, consents and payment approval (#15016)

Same recipe, same script, one client. psd2-service reads accounts, balances and transactions with it,
and runs the consent and SCA steps with it.

**Order.** The confinement of this client is in the sca-service and consent-service images; the grant is
in the policy bundles.

1. Create the `openbank-psd2` client only after the sca-service and consent-service images containing
   this change are live. Check the running image of both, not the merge.
2. Where the client already exists, disable it before the policy bundles sync and enable it once both
   images are live, or bring both images live before the policy.
3. Provision it before the psd2-service change that uses it syncs: the secret reference is required, so
   the pod does not start without it.

**Rollback.** Before returning either service to an earlier image, disable the client. A full revert
removes the grant first: disable the client, sync the reverted policy, then return the images.

**Domestic payment initiation (#15016).** The domestic rail accepts instructions for multiple
debtor accounts from this identity. Before syncing the bundle that adds this grant, disable the
client and wait for outstanding access tokens to expire, or verify both conditions below first.
Keep the client disabled until both conditions hold.

- The running domestic-payment image reserves the `psd2-payment:` namespace, verifies the debtor
  account and confines reads to that namespace.
- The running psd2-service image either has no initiation route or enforces the consent, SCA,
  account authority and TPP checks in the domestic-payment threat model.

Before rolling either image back, disable the client, wait for issued tokens to expire and remove
the domestic grant from the policy bundles. Verify denial of create and read before rollback.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-psd2` | `keycloak/psd2-service` | `psd2-service-m2m-oidc` (psd2) | `PSD2_CLIENT_SECRET` |

### Catalog readers (product-catalog would-DENY triage)

Catalog machine readers use their dedicated identities with the `catalog:read` scope.
`product_catalog_rest_ext.rego` grants `catalog.read` to those identities.

| Keycloak client | Live change | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|---|
| `openbank-card-issuance` | **new client** + service-account user (ROLE_API) | `keycloak/card-issuance-service` | `card-issuance-service-m2m-oidc` (payments) | `CARD_ISSUANCE_CLIENT_SECRET` |
| `openbank-document` | add default client scope `catalog:read` | unchanged | unchanged | unchanged |
| `openbank-billing` | add default client scope `catalog:read` | unchanged | unchanged | unchanged |
| `openbank-lending` | add default client scope `catalog:read` | unchanged | unchanged | unchanged |
| `openbank-interest` | verify or reconcile default client scope `catalog:read` on the existing Ledger client | unchanged | unchanged | unchanged |

Create the card-issuance client and seed its KV entry before GitOps syncs its required
environment binding. Reconcile each reader's default scope before the service starts using its
dedicated client to read Catalog.

Interest uses the existing `openbank-interest` client for Catalog and Ledger. Check the persisted
realm after deploying the Catalog policy. The realm template declares the default scope. An
existing realm can still require explicit reconciliation. Use the existing read-only admin
session. The check reports default scope assignment and the configured inclusion of the Catalog
scope in the token's `scope` claim, without obtaining a workload token.

```bash
(
  set -e -o pipefail
  interest_client_id=$($KC get clients -r openbank -q clientId=openbank-interest --fields id,clientId |
    jq -er '[.[] | select(.clientId == "openbank-interest") | .id]
      | if length == 1 and (.[0] | type) == "string" and (.[0] | length) > 0
        then .[0] else error("Expected one Interest client with an ID") end')
  $KC get "clients/$interest_client_id/default-client-scopes" -r openbank --fields name,attributes |
    jq -e '
      if type != "array" or any(.[]; type != "object" or (.name | type) != "string")
      then error("Expected default client scope entries") else . end
      | [.[] | select(.name == "catalog:read")] as $catalog
      | {
          profileDefault: ([.[] | select(.name == "profile")] | length == 1),
          rolesDefault: ([.[] | select(.name == "roles")] | length == 1),
          catalogReadDefault: ($catalog | length == 1),
          catalogReadInTokenScope:
            (if ($catalog | length) == 0 then "not-assigned"
             elif ($catalog | length) != 1 then "unknown"
             elif ($catalog[0].attributes | type) != "object" then "unknown"
             else $catalog[0].attributes["include.in.token.scope"] as $include
               | if $include == null then "default-enabled"
                 elif ($include | type) != "string" then "unknown"
                 elif ($include | ascii_downcase) == "true" then "enabled"
                 else "disabled" end
             end)
        }
      | if .profileDefault and .rolesDefault and .catalogReadDefault then .
        else error("Interest client lacks a required default scope: \(.)") end'
)
```

[Keycloak 26.8.2](https://github.com/keycloak/keycloak/blob/26.8.2/server-spi/src/main/java/org/keycloak/models/ClientScopeModel.java)
includes the scope by default when its attributes map is present and the flag is absent. An
unavailable attributes map leaves inclusion unknown. A duplicate Catalog scope also needs owner
review. When the scope is assigned but inclusion is disabled, Catalog cannot derive
`CATALOG_SCOPE_READ` from that scope. Review the shared scope definition and its other consumers
before changing it.

If the scope is missing, the realm owner reconciles the default scope on that client through the
additive change procedure above. Keep its existing Ledger grants and credential. A clean
configuration check establishes what is persisted. Then verify that the Interest event-cursor poll
succeeds and observe comparable signed Product IR inputs separately.


Use the same bounded time window for the Interest cursor outcome and Catalog's route/status
counts for `GET /api/v2/events`. Those Catalog counts include all callers. Use an existing
approved trace correlation when attributing a status to Interest, and leave the caller unknown
when only aggregates are available.

- **401 from Catalog.** Start with authentication. Check the effective Interest Catalog client
  and target route, then the effective Catalog listener and issuer settings. Ask the owner to
  check the existing sanitized authentication outcome for that request.
- **403 from Catalog.** Check both authorization layers. The resource requires
  `CATALOG_SCOPE_READ` for the Interest service account. Catalog derives it from `catalog:read`
  in the configured token scope claim. The OPA rule for `catalog.read` also requires the
  named Interest service principal and `ROLE_API`. Check the effective enforcement mode.
  The Catalog component declares advisory mode (`AUTHZ_ENFORCE=false`), so a policy denial
  in that mode cannot explain a 403. Catalog's `openbank_authz_decisions_total` with
  `action="catalog.read"` and `outcome="deny"` distinguishes observed policy denials by the
  `enforced` label. Several routes share this action. Absence of the series alone leaves the
  layer unconfirmed, including when a request stops at the resource role check.

Record only outcome classes, timestamps and counts. Keep tokens, identity claims and raw
decision inputs out of the report.

### Tax reporting — pension read models (#12425)

Same recipe, same script, one client. tax-reporting-service is not yet deployed by gitops, so no
ExternalSecret exists for it; when its component is added, the consuming env var is
`OIDC_TAX_REPORTING_CLIENT_SECRET` (`quarkus.oidc-client` in its `application.yaml`), referenced
`optional: false` like every other per-service client.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-tax-reporting` | `keycloak/tax-reporting-service` | — (service not deployed yet) | `TAX_REPORTING_CLIENT_SECRET` |

pension-fund-service admits `pension-fund.reporting.read` and pension-service admits
`pension.reporting.aggregate` for this identity alone among machines; it reaches nothing else on
either service.

### Regulatory obligations watcher (agent identity)

Same recipe, one client. It is the agent's own identity for the fetch broker (ADR-0387 S4): its
mappers set `sub` to `agent:regulatory-obligations-watcher` and add `openbank-fetch-broker` to
`aud`, and it holds no realm role. After the import, mint one token and check both claims.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-regulatory-obligations-watcher` | `keycloak/regulatory-obligations-watcher` | `regulatory-obligations-watcher-oidc` (`regulatory-obligations-watcher`) | `REGULATORY_WATCHER_CLIENT_SECRET` |
| `openbank-vuln-intel-watcher` | `keycloak/vuln-intel-watcher` | `vuln-intel-watcher-oidc` (`vuln-intel-watcher`) | `VULN_INTEL_WATCHER_CLIENT_SECRET` |

### Pension company ledger instance (ledger-pension-co)

Same recipe, one client, with one difference: **no `add-roles` step**. The instance used to project
the bank's `account-service` KV entry, which is the shared `openbank-services` secret. Its own
client replaces that copy. The ledger module registers an OIDC-filtered rest client
(FX revaluation), so the Deployment must carry a provisioned secret. But that job is switched off
for this instance, so the service account holds no realm role and is granted nothing upstream.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-ledger-pension-co` | `keycloak/ledger-pension-co` | `ledger-service-oidc` (ledger-pension-co) | `LEDGER_PENSION_CO_CLIENT_SECRET` |
| `openbank-pension-fund` | `keycloak/pension-fund-service` | `pension-fund-service-m2m-oidc` (pension-fund) | `PENSION_FUND_CLIENT_SECRET` |

```sh
jq '.clients[] | select(.clientId=="openbank-ledger-pension-co") | del(.secret)' \
  openbank-infra/gitops/components/keycloak/realm-template.json \
  | $KC create clients -r openbank -f -
ID=$($KC get clients -r openbank -q clientId=openbank-ledger-pension-co --fields id --format csv --noquotes)
# NO add-roles step. The service account must hold no realm role.
$KC get clients/$ID/client-secret -r openbank | jq -j .value \
  | bao kv put openbank/keycloak/ledger-pension-co client_id="$ID" client_secret=-
```

Verify without revealing: the service account's `role-mappings/realm` holds no `ROLE_*` role, and the
stored secret length equals Keycloak's. Seed it BEFORE the manifest syncs, because the env ref is
required. Then `kubectl -n ledger-pension-co annotate externalsecret ledger-service-oidc force-sync="$(date +%s)" --overwrite`
must report `SecretSynced`, and the ledger pod must roll and become Ready.

### Treasury deal postings (ADR-0315)

Same recipe, same script, one client — created with the service it serves, not in a later sweep.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-treasury` | `keycloak/treasury` | `treasury-service-m2m-oidc` (treasury) | `TREASURY_CLIENT_SECRET` |
| `openbank-finrep` | `keycloak/finrep` | `finrep-service-m2m-oidc` (finrep) | `FINREP_CLIENT_SECRET` |

Its whole upstream grant is `service-treasury-ledger-post` in `ledger_rest_ext.rego`: `ledger.create`
and nothing else. Treasury reverses a settled deal by posting an offsetting journal, so it never needs
`ledger.reverse`. Provision BEFORE the treasury component first syncs: the env ref is
`optional: false`, so a missing KV entry holds the pod in `CreateContainerConfigError`.

### Delegation external disclosure (#9237)

Same recipe, one client, one difference: the Vault entry is **not** `keycloak/<service>`. The
consumer is the existing `delegation-service-oidc` ExternalSecret, which reads property
`OIDC_CLIENT_SECRET` of KV key `delegation-disclosure-service` into `DISCLOSURE_OIDC_CLIENT_SECRET`.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-delegation-disclosure` | `delegation-disclosure-service` (`OIDC_CLIENT_SECRET`) | `delegation-service-oidc` (delegation) | `DELEGATION_DISCLOSURE_CLIENT_SECRET` |

document-service admits this caller only by `input.principal.id ==
"service-account-openbank-delegation-disclosure"`, so the client needs the `profile` scope like
every other per-service client. Without it the token has no `preferred_username` and the export
is denied with a 403.

### kyc-service — sanctions screens and party register read (#15723)

Same recipe, same script, one more client. The named oidc-client `m2m` consumes it in the `kyc`
namespace. kyc-service's case-open call to the case coordinator stays on the shared client: that
route is `ROLE_OPERATOR`-gated and the dedicated client holds `ROLE_API` only.

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-kyc` | `keycloak/kyc-service` | `kyc-service-m2m-oidc` (kyc) | `KYC_CLIENT_SECRET` |

**Rollout gate:** before the kyc-service manifest or image rolls, the owner must create
`openbank-kyc` in the LIVE realm, give `service-account-openbank-kyc` exactly `ROLE_API`, and
write Keycloak's generated secret to `openbank/keycloak/kyc-service` as `client_id` and
`client_secret` without printing it. Then sync `kyc-service-m2m-oidc` and confirm `SecretSynced`.
Only then roll the pod. A missing client or KV secret makes token acquisition fail; a missing
`ROLE_API` makes the callees answer 403. In either case both party reads and v1/v3 sanctions
screening fail — screening fails closed and the party reconciliation does not report a successful
pass. The required env ref keeps a missing Kubernetes Secret visible as
`CreateContainerConfigError` rather than starting with an empty credential.

Rollback is the reverse of the consumer only: revert the consuming change and the pod returns to
the shared client for every call. The Keycloak client and Vault entry can stay, since nothing else
presents them. At the next realm-import reconcile, pass the same secret as `KYC_CLIENT_SECRET` and
add this client to the OpenBao import artifact by additive merge; until then the nightly drift job
deliberately reports the new template client as absent from that artifact.

### Factoring proof of concept (sandbox)

| Keycloak client | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|
| `openbank-factoring` | `keycloak/factoring-service` | `factoring-service-m2m-oidc` (factoring) | `FACTORING_CLIENT_SECRET` |

Seed the KV entry (property `client_secret`) and add the client and its service-account user to the
OpenBao import artifact by additive merge, with the same secret. Where a realm already has the client,
keep its secret instead of minting a new one. Between the two changes the nightly drift job reports the
client as present on one side only.

### Synthetic journey identity: Product Catalog read (#7324)

One client, and it differs from the batches above in two ways: it holds **no realm role at all**
(not `ROLE_API`), and its only grant is a **client scope** the live realm does not have yet.

| Keycloak object | Source | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|---|
| client scope `catalog:read` | `.clientScopes[]` entry in `realm-template.json` | none | none | none |
| client `openbank-synthetic-catalog-read` | `.clients[]` entry in `realm-template.json` | `keycloak/synthetic-catalog-read` | `journey-product-catalog-read-oidc` (observability) | `SYNTHETIC_CATALOG_READ_CLIENT_SECRET` |

Order matters: create the scope first, or the client's `defaultClientScopes` reference drops
silently (Keycloak logs `Referenced client scope ... doesn't exist. Ignoring`) and the token
carries an empty `scope`, so product-catalog answers 403.

```sh
T=openbank-infra/gitops/components/keycloak/realm-template.json
# 1. the scope (not a realm default: only a client that lists it receives it)
jq '.clientScopes[] | select(.name=="catalog:read")' "$T" | $KC create client-scopes -r openbank -f -
# 2. the client, WITHOUT its placeholder secret; Keycloak generates one server-side
jq '.clients[] | select(.clientId=="openbank-synthetic-catalog-read") | del(.secret)' "$T" \
  | $KC create clients -r openbank -f -
ID=$($KC get clients -r openbank -q clientId=openbank-synthetic-catalog-read --fields id --format csv --noquotes)
# 3. NO add-roles step. The service account must hold no realm role.
# 4. secret Keycloak -> Vault KV through a pipe, never printed
$KC get clients/$ID/client-secret -r openbank | jq -r .value \
  | bao kv put openbank/keycloak/synthetic-catalog-read client_id=openbank-synthetic-catalog-read client_secret=-
```

Verify without revealing: `$KC get clients/$ID/default-client-scopes -r openbank` lists exactly
`basic` and `catalog:read`; `.../users/<sa-id>/role-mappings/realm` holds no `ROLE_*` role;
`kubectl -n observability annotate externalsecret journey-product-catalog-read-oidc force-sync="$(date +%s)" --overwrite`
reports `SecretSynced`. Acceptance is the next scheduled Job exiting 0 with all three checks passing
(200, JSON, array). Before the KV entry exists the CronJob still runs (its secret ref is
`optional: true`) and fails red with `credential absent` in its log, never a crash loop.

### Synthetic fx-read client (`fx:read`)

Same shape as the catalog-read client above: a scope plus one secretless-placeholder client, no
realm role, secret generated by Keycloak and piped to Vault.

| Keycloak object | Source | Vault KV (`openbank/`) | ExternalSecret (namespace) | Render-script variable |
|---|---|---|---|---|
| client scope `fx:read` | `.clientScopes[]` entry in `realm-template.json` | none | none | none |
| client `openbank-synthetic-fx-read` | `.clients[]` entry in `realm-template.json` | `keycloak/synthetic-fx-read` | `journey-fx-read-oidc` (observability) | `SYNTHETIC_FX_READ_CLIENT_SECRET` |

```sh
T=openbank-infra/gitops/components/keycloak/realm-template.json
jq '.clientScopes[] | select(.name=="fx:read")' "$T" | $KC create client-scopes -r openbank -f -
jq '.clients[] | select(.clientId=="openbank-synthetic-fx-read") | del(.secret)' "$T" \
  | $KC create clients -r openbank -f -
ID=$($KC get clients -r openbank -q clientId=openbank-synthetic-fx-read --fields id --format csv --noquotes)
# NO add-roles step. The service account must hold no realm role.
$KC get clients/$ID/client-secret -r openbank | jq -r .value \
  | bao kv put openbank/keycloak/synthetic-fx-read client_id=openbank-synthetic-fx-read client_secret=-
```

Verify: `default-client-scopes` lists exactly `basic`, `profile` and `fx:read` (`profile` carries `preferred_username`, which the rego `machine_named` grant matches); the service account holds no
`ROLE_*` mapping; `kubectl -n observability annotate externalsecret journey-fx-read-oidc force-sync="$(date +%s)" --overwrite`
reports `SecretSynced`.

The template declares `clientScopes`, and a realm import that declares **any** client scope skips
Keycloak's built-in defaults (`basic`, `roles`, `profile`, ...). The template therefore carries the
full KC 26.6.3 default set plus `catalog:read`, and `defaultDefaultClientScopes` /
`defaultOptionalClientScopes` as Keycloak creates them. Measured on a throwaway 26.6.3 import: every
existing service-account client mints a token with the same claims as before. Re-check that after a
Keycloak major upgrade changes its default scopes.

## What this does NOT fix

The two artifacts can still diverge tomorrow; this reconciles them once and detects
the next divergence. Making them structurally unable to diverge is a larger change
with its own decision to take — the shape is an ExternalSecret whose
`spec.target.template.templateFrom` renders the committed template out of a
ConfigMap ArgoCD manages, substituting only the `__PLACEHOLDER__` tokens from Vault
KV. That makes the repo the structure of record and Vault the credential store,
which is what each is actually good for. It also changes what a cold start produces,
so it wants verification against a local Keycloak and a deliberate go-ahead, not a
drive-by.
