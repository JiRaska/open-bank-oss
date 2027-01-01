# Four-eyes by person, not by account

`com.openbank.libs.governance.Proposal` is the fleet's maker-checker primitive. A
four-eyes control compares the two people who act on a decision. Comparing their
ACCOUNTS is not enough: one natural person with two staff accounts would satisfy an
account comparison on their own.

## The rule

- **Who acts is a `StaffIdentity`** (libs-domain): the account, the person id, and
  whether the sign-in used a second factor. `StaffIdentities.from(JsonWebToken)`
  (libs-runtime) reads it from the VERIFIED access token: `person_id` and `amr`.
- **`Proposal.propose`** records the proposer's person id and a mandatory expiry
  (at most seven days). No person id: the proposal cannot be made.
- **`approveBy` / `rejectBy`** compare PERSON ids and refuse:
  the proposer's person on any of their accounts; a missing person id on either side;
  a caller-supplied conflicted person; a confirmation without a second factor; an
  expired proposal.
- **`withdrawBy`**: only the proposing person may withdraw. A pending proposal is
  replaced only after it is withdrawn or has expired — never silently, and a proposer
  cannot stall a decision beyond the expiry.
- **No fallback.** The older account-only verbs refuse a person-bound proposal.
- **A proposal without a person id or an expiry** (rows written before this rule) is
  inert: it never blocks a new proposal and can never be confirmed.

## Where the identity comes from

The Keycloak realm declares a `person_id` user-profile attribute (admin-edit only) and
maps it, together with `amr`, into the access token. Every account of one person carries
the same `person_id` — the HR employee number. Keycloak cannot enforce that the value is
assigned correctly; that is covered by admin-only edit, admin events and the joiner/mover
review.

## Request approvals (`ApprovalStore`)

The approvals `AuthorizeInterceptor` issues (ADR-0155) also use the person id, more leniently than
`Proposal`, because their makers include customers, machines and accounts without one:

- The interceptor passes the maker's `person_id` to `ApprovalStore.createByPerson`, and
  `ApprovalEndpointSupport` passes the checker's to `decideByPerson`, both from the verified token.
- **Both present and equal: refused (403)**, on any account, in the same atomic step as the account
  comparison. The account comparison always applies as well.
- **Missing on either side: accounts are compared**, as before. The decision is logged and counted as
  `openbank.authz.four_eyes{outcome="decided_without_person"}`. A maker verified as an agent or a
  service account needs no person id and is not counted.
- **`openbank.approval.require-person-id=true`** (default `false`) refuses (403) a decision missing a
  person id instead. Turn it on once that counter stays at zero for the service. A customer maker has
  no person id, so do not turn it on where customers are makers.
- **Coverage:** `RedisApprovalStore` and the Postgres stores of settlement and sca keep the maker's person
  id. The Postgres store of domestic-payment has no column for it yet, so its decisions are
  account-only and counted, and with the property on it refuses every decision on a person's request.

The person id is not part of the approval API response and is never logged.

## Adopting it in a service

A call site becomes person-bound when it calls `propose` with a `StaffIdentity` and
stores the person id and expiry with the proposal. Call sites that still use the
account-only API behave exactly as before until they adopt it.

## Staff tenant evidence for native financial commands (#20857)

Two resource-scoped decisions use the existing own-tenant operator rule. The staff
issuer must manage the scalar `tenant` claim as an administrator-only, single-valued
institution assignment. Verify issuer, audience, session and person evidence on the
staff service token, including after any delegation. Reject a missing, blank, malformed
or multiple assignment. Never derive membership from a role, customer field, request
header, a realm default or a user-editable profile. Deployment requires the identity
owner to attest the claim source and its lifecycle, including transfers and revocation.
No existing staff role by itself proves membership.

For `sctInstPayment.recall` the local payment lookup supplies the originating institution.
For `transaction.approval.decide` the protected object is the pending reversal
proposal. The issuer tenant of its authenticated maker is recorded at issue time.
This does not change the maker's original transaction permissions. The resolver
confirms the stored action and proposal before publishing resource attributes.
The interceptor attaches both attributes only for these exact verbs. No role,
agent, client or policy matrix changes are required. Absence of the claim, an
ambiguous resolver, missing ownership or a mismatch denies the operation.

Deploy schema changes before the issuer-aware services. Verify staff attributes
and immutable source provenance before activation. Restart submissions only after
pre-upgrade pending reversals have expired or been reconciled. A legacy record
without tenant evidence cannot be decided or consumed. During rollback, suspend
new proposals and reconcile pending and consumed entries before restoring versions
that cannot check this evidence. Retain the immutable audit history. Test the
same-tenant, cross-tenant, second-account, stale proposal and one-use retry cases
with synthetic data and separate staff sessions.
