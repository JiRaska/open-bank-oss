# Scheduled synthetic own-account transfer

The sandbox kustomization renders a suspended UTC CronJob. It uses a dedicated active SYNTHETIC
party, its two owned CZK accounts, and a read-only ledger proof identity. The account-overview
fixture has its own party and pinned balance.

The fixture requires a source balance of at least CZK 0.01. Match the Edge and Ledger account
configuration to the same two fixture IDs, and configure the trusted taint principals at the Edge,
Transaction and Ledger hops. Keep the schedule suspended until the compatible service versions and
fixture are available.

The `journey-synthetic-transfer-fixture` Secret supplies these values.

- `CUSTOMER_BASE`, `CUSTOMER_TOKEN_URL` and `CUSTOMER_CLIENT_SECRET` for the
  `openbank-synthetic-transfer` customer.
- `LEDGER_BASE`, `LEDGER_TOKEN_URL` and `LEDGER_CLIENT_SECRET` for the
  `openbank-synthetic-transfer-verifier` reader.
- `FIXTURE_SOURCE_ACCOUNT` and `FIXTURE_TARGET_ACCOUNT` for the pinned accounts.
- `FIXTURE_SOURCE_BOOKED_CZK` and `FIXTURE_TARGET_BOOKED_CZK` for their expected opening balances.

The Keycloak template declares the verifier and its service account disabled. Its only realm role
assignment is `ROLE_API`. The realm renderer expects `SYNTHETIC_TRANSFER_VERIFIER_CLIENT_SECRET`
for the verifier credential. Before an approved sandbox run, the fixture owner provisions the
dedicated customer identity and enables the dedicated verifier in the sandbox issuer with its own
credential delivered through the fixture Secret.

The standalone `customer-persona.json` declares an unbound, disabled transfer client without a
secret. The shared customer realm has no transfer-customer secret dependency. After the fixture owner approves
sandbox provisioning, use
`openbank-infra/scripts/provision-synthetic-customer.sh` with `PERSONA=transfer`,
`ENABLE_TRANSFER_PERSONA=1`, the existing dedicated `SYNTHETIC_PARTY_ID`, and the approved
`PARTY_ADMIN_TOKEN`. The party must be an active SYNTHETIC individual named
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
