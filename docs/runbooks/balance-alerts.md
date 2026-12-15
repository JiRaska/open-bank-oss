# balance-service alerts

Alert procedures for balance rules in `prometheus-rules-reconciliation.yaml` that are not generated
into `svc-balance.md`.

## BalanceLedgerRestrictionIdentityMissing

`openbank_balance_ledger_restriction_identity_configured` has read 0, or no balance pod has exported
it, for 15 minutes. Balance calls the ledger's restriction inspect/permit/revoke endpoints with its
own Keycloak client (`openbank-balance`, named oidc-client `ledger-restriction`); the ledger admits
those actions for that identity only. Without the client secret balance still starts, logs
`ledger-restriction: no credential` at boot and refuses every restriction call before it reaches the
ledger. The refusal fails closed: no protected-funds permit is issued and the hold stays, so debtors'
protected allowances are not released and legal disbursements do not proceed.

1. Confirm which pods report 0: query the gauge by `pod`. One pod at 0 during a canary still refuses
   its share of requests.
2. Check the boot log of an affected pod for `ledger-restriction: no credential`.
3. Check that the `openbank-balance` client exists in the live realm and that the KV entry
   `keycloak/balance-service` holds `client_secret` (surfaced to the pod as
   `OIDC_M2M_CLIENT_SECRET`, an optional secret ref, so a missing value does not stop the pod).
4. Seed or fix the secret, restart balance, and confirm the gauge reads 1 on every pod.
5. If the gauge is absent rather than 0, balance is not running or not scraped: see the
   service-down alerts and `svc-balance.md` first.

Background: `openbank-balance-service/src/main/resources/docs/legal-protected-funds.en.md`.
