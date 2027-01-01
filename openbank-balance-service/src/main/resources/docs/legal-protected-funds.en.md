# Legal protected funds

Balance owns the protected amounts and allocation for CZK legal attachments. The Ledger remains responsible for deciding whether an exact posting may proceed; this service requests a restriction permit bound to that posting rather than bypassing the Ledger fence.

## Processing model

- `PUT /api/v1/balances/legal/proceedings/{proceedingsId}` applies a revisioned proceedings snapshot for one debtor and its attached accounts.
- `POST /api/v1/balances/legal/debits` allocates delivery-priority claims, protects the applicable allowance, reserves an authorised disbursement, and requests the corresponding Ledger permit. Its `Idempotency-Key` must equal `transactionId`.
- Overlapping proceedings share the statutory allowance. Same-day claims are allocated pro rata and protected remittance dates are preserved.
- Effective-dated pack values must be verified. If no verified period covers the delivery date, the nearest verified value is used provisionally, the condition is metered and logged, and settlement is upward-only when verified data arrives.
- Proceedings, decisions, canonical posting hashes, reservations, and release evidence are retained by Flyway V18. Rollback preserves this evidence rather than destructively rewriting legal history.

## Release safety

A permitted debit that was not booked is not released automatically. `ROLE_LEGAL_SUPERVISOR` creates a void request and a different `ROLE_LEGAL_APPROVER` approves it. "Different" is decided by username and by the token `sub`: either match is the same person. A request stored before migration V20 has no `sub`; its approval answers 409 until a supervisor requests the release again. Both routes require an idempotency key equal to the transaction id. Approval releases the Balance hold only after the Ledger reports the permit as `REVOKED` or `NONE`; the expiry scheduler reports overdue permits but never releases money.

Generic payment recovery and hold-expiry processing must not release `LEGAL_PROTECTED_WITHDRAWAL` or `LEGAL_REMITTANCE` holds. A legal hold expires only after its protected obligation has been booked and settled, or through the distinct human maker/checker legal release path above; a failed or abandoned generic payment attempt cannot remove that legal protection.

## Activation and operations

The runtime Ledger restriction-permit API from PR #18401 must be deployed before these Balance calls are enabled. The integration actions `balance.legal.apply` and `balance.legal.authorize` deliberately have no production OPA grant in this change, and this change adds no Ledger grant. The intended machine identities and their dedicated grants are a separate activation step.

Human release actions are granted separately with machine principals explicitly denied. Both remain in shadow step-up mode, not enforcement. Operators must monitor the provisional-parameter and overdue-unbooked-permit alerts before enabling integration traffic.

See `openapi.yaml`, migration `V18__legal_protected_funds.sql`, and `docs/threat-models/openbank-balance-service.md` for the API contract, storage guarantees, and abuse cases.

## Ledger restriction identity (#16324)

Restriction inspection, permit issuance and permit revocation call the ledger as balance's own
machine identity: Keycloak client `openbank-balance` (service account
`service-account-openbank-balance`, role `ROLE_API` only), selected by the named oidc-client
`ledger-restriction`. Every other outbound call keeps the shared service client. The ledger admits
these three actions for this identity only.

The credential comes from `OIDC_M2M_CLIENT_SECRET` (KV entry `keycloak/balance-service`, optional
secret ref). Without it balance still starts, logs a `ledger-restriction: no credential` warning at
boot, exports `openbank_balance_ledger_restriction_identity_configured` = 0, and refuses every
restriction inspect/permit/revoke call before it reaches the ledger. The refusal fails closed: no
permit is issued and the hold stays.

Owner steps: create the `openbank-balance` client in the live realm and the realm import artifact,
seed `keycloak/balance-service` (`client_secret`), restart balance, and confirm the gauge reads 1.
