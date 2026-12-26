# Scheduled synthetic own-account transfer

The sandbox kustomization renders a suspended UTC CronJob. It uses a dedicated active SYNTHETIC
party, its two owned CZK accounts, and a read-only ledger proof identity. The account-overview
fixture has its own party and pinned balance.

The fixture requires a source balance of at least CZK 0.01. Match the Edge and Ledger account
configuration to the same two fixture IDs, and configure the trusted taint principals at the Edge,
Transaction and Ledger hops. Keep the schedule suspended until the compatible service versions and
fixture are available.

The fixture app declares namespace-local ExternalSecrets for Customer Edge, Ledger and Account.
They read the independently owner-provisioned `synthetic-transfer/service-binding`
KV entry. Supply canonical UUIDs in `party_id`, `source_account_id` and
`target_account_id` after verifying that the active synthetic party owns both accounts.
The two account IDs must match the runner's values. Keep this identity-only entry
separate from the journey credentials. Once all three projections are Ready, the Account,
Customer Edge and Ledger workloads need a reviewed rollout to pick up their environment
values. Until then the optional references allow the workloads to start with their fixture
scope unavailable. Account's binding must be Ready and its reviewed rollout must be complete
before the synthetic Party is created or activated, so its onboarding bonus is excluded.
Check that the two account UUIDs are distinct before publishing the entry. A malformed
present UUID can prevent a service from starting.

To disable an active fixture, suspend the runner and disable the dedicated customer
identity through the reviewed procedure. Deleting the OpenBao source alone does not
remove retained target Secrets or values already in running pods. Reconcile all three retained
target Secrets as part of the rollback and roll out all three workloads through the reviewed process.

The `journey-synthetic-transfer-fixture` ExternalSecret projects the customer credential
from the provisioner's `keycloak/synthetic-transfer` entry. The fixture owner must create
the separate, sandbox-scoped `synthetic-transfer/journey` KV entry before enabling the
runner. Its fields are `customer_base`, `customer_token_url`, `ledger_token_url`,
`ledger_client_secret`, `fixture_source_account`, `fixture_target_account`,
`fixture_source_booked_czk` and `fixture_target_booked_czk`.
Before activation, the fixture owner must verify the exact approved sandbox Customer Edge
HTTPS origin for `customer_base` and the exact approved Keycloak HTTPS origins and
realm-specific token paths for `customer_token_url` and `ledger_token_url`. These settings
control where the runner sends the fixture bearer token and client credentials. An HTTPS
scheme alone does not establish that an origin is approved.

A loopback-only sidecar relays the synthetic journal proof GET to Ledger's existing
internal mTLS listener on port 8443. Only the sidecar mounts the client certificate.
It verifies the Ledger hostname and CA and forwards the scoped verifier bearer token.
The runner accepts no incoming pod traffic. Ledger admits the labelled runner pods
from observability on 8443. These NetworkPolicies constrain ingress only.
The runner retains the namespace's existing egress access.

The Keycloak template declares the verifier and its service account disabled. Its only realm role
assignment is `ROLE_API`. The realm renderer expects `SYNTHETIC_TRANSFER_VERIFIER_CLIENT_SECRET`
for the verifier credential. Before an approved sandbox run, the fixture owner provisions the
dedicated customer identity and enables the dedicated verifier in the sandbox issuer with its own
credential delivered through the fixture Secret.

The standalone `customer-persona.json` declares an unbound, disabled transfer client without a
secret. Its access token carries the `openbank-edge` custom audience; the shared customers realm
does not declare an `openbank-edge` client for a client-linked audience mapper. The shared customer
realm has no transfer-customer secret dependency. After the fixture owner approves
sandbox provisioning, use
`openbank-infra/scripts/provision-synthetic-customer.sh` with `PERSONA=transfer`,
`ENABLE_TRANSFER_PERSONA=1`, the existing dedicated `SYNTHETIC_PARTY_ID`, and the approved
`PARTY_ADMIN_TOKEN`.

`provision-synthetic-customer.sh` adds a missing protocol mapper by name and does not rewrite an
existing one. A client provisioned before the custom-audience fix can still hold
`openbank-edge-audience` with `included.client.audience: openbank-edge`. Keycloak then omits that
audience, and re-running the provisioner fails the mapper check. Delete that stale
`openbank-edge-audience` mapper on the live client, then re-run provisioning so the template mapper
is created with `included.custom.audience`. The same stale mapper can sit on
`openbank-synthetic-retail`. This repository change does not edit the live realm.

The party must be an active SYNTHETIC individual named
`OpenBank Synthetic Customer transfer`. The script verifies that party before provisioning and
refuses to rebind an existing client. The sandbox client becomes persistent only after its
exact token scope and identity have been verified. Store its generated credential in the dedicated
sandbox OpenBao entry. A subsequent sandbox realm import refresh must preserve the owner-approved
transfer entry (run the provisioner again against the refreshed import before restarting Keycloak).
The fixture owner supplies the party, both accounts, and
the separately scoped verifier before the CronJob is enabled.

The Edge provides the Europe/Prague booking date through the authenticated fixture endpoint.
The outbound and return legs each have one server-derived key per booking date. New outbound
bookings close 305 seconds before bank midnight. The journey observes
both customer histories and one scoped posted synthetic journal per leg. It checks the intermediate
balance deltas before the return and checks that both balances reach baseline. A same-day rerun
uses the visible legs and the same daily keys. If the bank date changes or the return cannot be
proven, the run fails and identifies the earlier bank date and the outbound transaction when known.
Unexpected prior balances or ambiguous evidence fail the run.

The sandbox Argo application syncs the fixture as a suspended CronJob. This stages the runner
without creating a Job. Verify both scoped accounts, all service versions and the fixture Secret
before authorizing the pilot run.

Render with `kubectl kustomize openbank-infra/gitops/components/sandbox-synthetic-transfer`. Run the local
loopback fixture with `python3 -m unittest discover -s openbank-infra/sandbox/synthetic-transfer`.
