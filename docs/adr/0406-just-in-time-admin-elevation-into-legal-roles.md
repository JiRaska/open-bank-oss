---
date: 2026-12-13
decision-status: proposed
delivery-status: partial
followup: "#18908 — move the sandbox-only elevation settings to an overlay before a second environment uses these manifests; confirm the ordinary restricted receipt visibility rule (D7)"
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [authz, security, admin-ui, audit]
summary: "An ADMIN may take over named legal roles for 60 minutes with a reason and ticket, from an OPA-checked server-side record; every use is audited and alerted. Tipping-off data needs a second-approved 30-minute scope. Sandbox only."
---

# ADR-0406 — Just-in-time admin elevation into legal roles

## Context

ADR-0397 D5 decided that legal data belongs to five legal roles and that `ADMIN` is deliberately
absent (`openbank-admin-ui/src/lib/auth/roles.ts`: "ADMIN is deliberately absent (ADR-0397 D5;
LegalInboxResource denies it)"). That is right for production and wrong for debugging and repair:
in the sandbox the person fixing a stuck legal case is an administrator who holds no legal role,
and the only way in today is to hand them a permanent Keycloak legal role, which is exactly the
standing access D5 exists to prevent. This ADR is needed because no ADR decides a temporary,
audited take-over of a role.

Adjacent decisions and why they do not cover it (read from `docs/adr/DIGEST.md`):

- **ADR-0047** limits a runtime control plane to break-glass *resilience* switches; it grants no
  data access to a person.
- **ADR-0224** bounds a staff MCP token to a *subset* of roles the person already holds; it never
  adds a role the person lacks.
- **ADR-0399** asks for a fresh passkey for declared actions; it raises assurance, not privilege.
- **ADR-0268** is the precedent for a sandbox-only flag (`openbank.aml.auto-clear`) kept off
  production; this ADR reuses its shape.
- Searching the tree for an existing elevation / impersonation / JIT mechanism
  (`git grep -iE "elevat|break.?glass|impersonat"` over `*.kt`, `*.rego`, `*.ts`) finds only the
  agent kill switch and MCP break-glass *reviews*: nothing that grants a role for a time.

The owner confirmed (2026-12-13) that the scope is ALL legal functions — legal-process, protected
accounts, mailboxes and funds release — write included.

## Decision

### D1. Request

A human `ROLE_ADMIN` calls `POST /api/v1/admin-elevations` on legal-process-service with a
mandatory `reason` (20–2000 characters), a mandatory `ticketRef` (an issue `#123` or a ticket key
`ABC-123`), the legal `roles` wanted and `access` = `READ` or `WRITE`. Anything missing or
malformed is a 400. One open elevation per admin.

### D2. Fixed TTL and scope

The TTL is fixed by config (`openbank.authz.admin-elevation.ttl`, 60 minutes, capped at 60 — the
service refuses to start with more). It starts at grant, not at request. Elevatable roles are
`ROLE_LEGAL_INTAKE`, `_OFFICER`, `_APPROVER`, `_COUNSEL`, `_SUPERVISOR`; `legal:restricted` is
never an elevatable *role* (it is reachable only through the separate scope in D7). `READ` reaches only `rules.yaml: admin_elevation.read_actions`; an unlisted
action counts as a write (fail closed). Second-person approval is a per-environment flag
(`openbank.authz.admin-elevation.require-approval`, default **true**): the request is then
`PENDING_APPROVAL` until a *different* ADMIN approves it (maker ≠ checker, also a table CHECK) or
rejects it (`POST /api/v1/admin-elevations/{id}/reject`, same rule).

A pending request expires 60 minutes after it was made. From then on it is absent from the approver
inbox and both decisions are refused (409), checked under the row lock. The first decision, read or
new request that meets an expired one closes it as `system:expiry`, so it never blocks a new request.

`READ` limits what the elevation adds, not what the admin already has. An action named `.read`,
`.list` or `.search` that the same person may perform without the elevated roles stays allowed. Any
other action is refused unless `admin_elevation.read_actions` lists it, even one that only reads
(`account.gsft.roster`). Legal and protected-account actions never qualify for the exception.

**Every action is classified.** `rules.yaml: admin_elevation` has three lists: `read_actions` (READ
and WRITE), `write_actions` (WRITE only) and `excluded_actions` (never; the restricted scope of D7 re-opens single reads). An elevated request for an
action in none of them is refused, unless the same person may perform it with the elevated roles
taken away. So a new action granted to a legal role stays out of reach until someone decides. The
gate `admin-elevation-actions` reports the gap at build time: it reads every endpoint of the services
that accept elevations and, in `opa-policy.yml`, also asks the policy which actions a legal role has.
An endpoint there without `@Authorize` fails the same gate, because the policy is never asked about it.
The gate's short list of exceptions gives a reason for each.

Excluded are tipping-off surfaces and actions that destroy data or evidence without a second
person. Approving a reply to a court is final once it is sent, and it stays a WRITE action: the
service never lets the person who drafted a reply approve it, under an elevation or without one.

### D3. A server-side record, checked by OPA via input — never a Keycloak role

The grant is a row in `legal_admin_elevation`, bound to the verified token's `sub` (the user id),
never to `preferred_username`: a renamed or re-issued username never inherits an elevation, and
the requester ≠ approver check compares `sub` too. A Quarkus `SecurityIdentityAugmentor` adds the
record's roles to the request's identity only for a verified human ADMIN token with a live record.
libs-runtime forwards the record as `attributes.admin_elevation_{id,expires_at,roles,access}`;
these are set by in-process code from the service's own database, never from a header or claim.
`rest.rego` denies elevated application actions when the policy configuration or elevation
attributes are missing or invalid. It also checks the human admin identity, expiry, role scope,
excluded actions and read-only access. The elevation lifecycle endpoints retain their ordinary
authorization, so an administrator can end an elevation even when its policy data is unavailable.

**Other services (slice 2, ordinary elevations only).** account-service (protected-account requests) and balance-service
(release of an unbooked legal debit) hold no copy of the record. Per ADMIN request each asks
legal-process `GET /api/v1/internal/admin-elevations/live` with its own machine identity, and adds
the roles only if the returned subject equals the token's `sub`. Before the handler runs it asks
again with `POST /api/v1/internal/admin-elevations/{id}/uses`, which re-checks the grant under the
row lock and appends the request to the same hash chain, its path prefixed with the calling service.
Only those two service accounts may call either route. Nothing is cached, so "End now" applies to
the next request everywhere. No answer to the first call means no elevation (403); a refused second
call is 403 and an unreachable one 503.

### D4. Audit and alert

Every lifecycle step (`REQUESTED`, `APPROVED`, `REJECTED`, `GRANTED`, `ENDED`) and every request made under an
elevation appends a row to `legal_admin_elevation_log` — actor, roles, access, reason, ticket,
expiry, method, path — before the resource runs. The table is append-only (trigger) and SHA-256
hash-chained (each row hashes its fields and its predecessor's hash, the ADR-0133 shape), so a
rewritten row is detectable even by someone who can disable the trigger. Each append also advances
the local V13 writer head and writes a byte-canonical commitment to `legal_admin_elevation_anchor_outbox`
in the same transaction. A relay sends that payload to audit-service only after commit, outside any
JDBC transaction; audit-service appends it to its ADR-0133 chain and advances an independent,
strictly sequential watermark atomically. Verification recomputes the local chain and requires its
head to equal that watermark: a missing, stale or different watermark is not intact. Consequently
rewriting both local tables, or truncating the tail before V13 seeds its head from `max(seq)`, cannot
legitimize deletion. No network call is made inside the append transaction, and verification retries
an append/read race after confirming its local snapshot changed. The filter locks the
grant row, verifies the caller and current grant, then records the audit event in the same
transaction. It checks expiry again after the audit write, which can wait for the chain lock.
Admission that follows revocation or expiry is refused (403), and an audit database failure
returns 503. Requests admitted by this filter, or by the `uses` call above, increment
`openbank_legal_admin_elevation_requests_total{access}` before the resource authorization and
handler run. An increase triggers `LegalAdminElevationInUse` at warning severity.

Quarkus refuses a caller without the method's `@RolesAllowed` role before any request filter runs.
Those attempts are recorded from the authorization-failure event, after the refusal, with the case id
when the elevation is restricted and the URL names a case. Nothing was
served, so a failed write there is logged and cannot turn into a 503. account-service and
balance-service do the same through the `uses` call; if legal-process is down at that moment the
refused attempt is only in the service's own log.

A rejection is logged as `REJECTED` with the rejecting admin, distinct from the requester
withdrawing (`ENDED`) and from expiry (`ENDED` by `system:expiry`). The event name was always part
of the hashed fields, so existing rows keep their hashes.

A sequence number is the locked head plus one, so an append that rolls back leaves no gap.
audit-service records every link it accepts: a redelivery of any of them is a no-op, and a
different link at a used position is refused and goes to the dead-letter topic.

### D5. Sandbox on, production off

`openbank.authz.admin-elevation.enabled` defaults to `false`. The sandbox legal-process manifest
sets it `true`, and approval `false`, so an ordinary request there is granted at once and never
appears in the approver inbox; only tests exercise that path. A restricted request (D7) always waits
in the inbox for a second admin, in the sandbox too, and expires after 60 minutes. The
account-service and balance-service sandbox manifests set the flag too, under the same boot check
and gate.

The **runtime check is the authoritative control**. With the flag on, a service refuses to start
unless `openbank.deployment-environment` is exactly the string `sandbox`. A missing or empty label,
different case, surrounding whitespace or any other value is refused at boot. Elevation against
production ISDS is refused too.

All three participating services also require `authz.enforce=true` when elevation is enabled.
The startup check reads the same configuration as the authorization interceptor. This keeps the
OPA READ and exclusion restrictions active before any elevated role can be used.

The enforced gate `admin-elevation-prod-disabled` is **defence in depth**. It checks presence, not
value: any file in the repository that mentions the flag or the label must be on the gate's
explicit allowlist, and the configuration files on it are pinned to their exact text. Only
`rules.yaml: admin_elevation.sandbox_manifests` may enable the flag.

Neither control covers someone deliberately labelling a production deployment `sandbox` and
enabling the flag there. That is left to review of the manifest and access to the cluster. The gate
alone also cannot see configuration outside this repository, names assembled at run time, other
encodings or compressed content; the runtime check still applies to those.

**Reuse of the sandbox path.** The legal-process component is one plain manifest directory without
a per-environment overlay, so the three settings (flag on, label `sandbox`, approval off) sit in it.
The account-service and balance-service components carry the flag and the label in the same way.
Pointing another cluster at any of these paths would enable elevation there and also satisfy the
runtime check. Today one Argo CD application uses each. Before a second environment does, these entries
must move to a sandbox-only overlay or be removed; a comment beside them says so.

### D6. Admin-ui

An ADMIN sees a "Legal take-over" form (reason, ticket, roles, READ/WRITE) when the flag is on,
and, while elevated, a banner on every page with a live countdown to expiry and an "End now"
button. The console widens the legal pages only while the service reports a live elevation; the
service remains the control.

The same page holds the approver inbox: pending requests with the requester's username and token
`sub`, when the request was made and how long ago, roles, access, reason and ticket, and buttons to
approve or reject. The username is stored at request time for display only; every check uses `sub`.
The caller's own requests show no buttons, and the service refuses a self-decision regardless.

### D7. Tipping-off and AML: a separate restricted scope

`legal:restricted` (criminal seizures, AML-restricted cases, FIU and other tipping-off bases) and
`rules.yaml: admin_elevation.excluded_actions` stay closed to an ordinary elevation, READ or WRITE.
Two examples of exclusions:

- `legal.court-notification.unmatched.read`. An unmatched obligation has no case to approve.
- `account.protected.client-document-erase`. Erasure cannot be undone and one person is enough for
  it, so it stays with compliance and counsel in their own role. The account-service policy refuses
  it under an elevation as well, so either guard alone is sufficient. The restricted scope never
  re-opens it.

Under an ordinary elevation, protection status and the list of client documents (ids, kinds and
times, no content) are READ. Handing a document over is WRITE.

The owner allowed restricted reads on 2026-12-18 and limited each approval to **one case** on
2026-12-28. This replaces the provisional service-wide grant.

- **Explicit.** A restricted request carries `restricted: true` and exactly one `caseId` (UUID).
  An ordinary request omits `caseId`. Neither WRITE nor a role implies this scope. Naming
  `legal:restricted` as a role still returns 400.
- **Second person, every environment.** A restricted request is always `PENDING_APPROVAL` until a
  *different* ADMIN approves it, sandbox included. This is per scope and independent of
  `require-approval` (which still governs the ordinary scope). The store refuses a self-granted
  restricted row; the table refuses an active one without a different approver; the augmentor adds
  `legal:restricted` only for an approved one; `rest.rego` vetoes every elevated application action
  if the restricted flag (or `legal:restricted` on the principal) lacks a forwarded approval or UUID.
- **Confirm the case.** The approver sees the UUID in the pending request and must repeat
  `{"restricted": true, "caseId": "<same UUID>"}`. A missing or different acknowledgement
  returns 409 and grants nothing. Approval cannot redirect a request to another case. The second
  admin can reject it. The 60-minute pending limit and the `REJECTED` event of D2 still apply.
- **Read only within that case.** Legal Process checks the approved UUID against the case stored
  for the resource. A receipt, reply, attachment or restriction effect must belong to that case
  alone. Check every instrument revision linking the evidence. Neither a shared nor an unlinked
  receipt qualifies. A court receipt identifies the notice but cannot tie the account trigger to
  one case. Court notifications and unmatched obligations therefore stay hidden. Apply the case
  filter before ordering, paging and counting, and before returning any bytes. An out-of-scope
  record is absent from results. Admitted detail lookups return 404 outside the scope.
  Even WRITE adds no write access to the case. Ordinary staff rules are unchanged.
- **Legal Process only.** A grant for a case cannot be used in account-service or balance-service.
  The internal `live` lookup returns 404 for that grant. The `uses` call rejects it with 409,
  including when a worker previously observed a grant. Neither service receives the case UUID,
  the restricted clearance or a reduced copy of the grant. Ordinary verification and use are
  unchanged. With elevation disabled both routes return 404.
- **30 minutes.** `openbank.authz.admin-elevation.restricted-ttl` (default and cap 30 minutes, never
  longer than the ordinary TTL), enforced by the service, a table CHECK, and `rest.rego`, which
  hard-caps `rules.yaml: admin_elevation.restricted.ttl_minutes` at 30 and bounds the forwarded
  expiry by the forwarded grant time.
- **Machines never.** The existing machine veto applies unchanged.
- **Critical, content-free alert.** Each admitted restricted request increments an unlabelled
  counter; `LegalAdminElevationRestrictedInUse` pages as `critical` with a static summary that
  names no case, subject or person (`critical-alert-egress`).
- **Two identifiers in the hash chain.** `scope_case_id` records the approved UUID on restricted
  use, including lists and indirect paths. `case_id` records only the case named in the URL. It
  stays null on a list or a receipt, reply or notification URL without a case. On a refused
  attempt the URL may name a different case. Never infer the approved scope from the URL.
  Record the path and numeric list offset, never the result rows, body or other query values.
- **UI.** The request form has a separate, unticked checkbox and a required UUID when selected.
  The approver confirms that UUID. The pending and active banners display the approved scope.

OPA checks the stored scope and its expiry at the action boundary. Even when an action passes
that check, Legal Process verifies ownership of the requested data before returning it.
An action in `admin_elevation.restricted.read_actions` never authorises every row.
Only excluded reads can be reopened. `rest.rego` ignores the list if any entry is not a read.
The gate `admin-elevation-actions` requires each listed action to be excluded and served only
by GET or HEAD. The unmatched queue has no single case and stays closed under this scope.
A restricted grant permits only legal reads and the separate elevation lifecycle operations.
Inbox run history covers whole mailboxes and remains closed. The ordinary exception for the
administrator's own permissions never expands this case grant.

**Upgrade and rollback.** End every active grant and cancel or reject all pending requests
before upgrading. Keep elevation disabled across all services until every replica, policy
reader and console understands the binding. An older replica can still treat a scoped grant
as global. V18 leaves the new fields null for old rows. An unbound restricted record grants
nothing and cannot be approved. Never infer a case from the ticket or rewrite the old audit chain.
Before a rollback, end grants, disable elevation and keep it off through the rollback.
Retain the evidence. See the [rollout checklist](../runbooks/legal-process-alerts.md#single-case-upgrade-and-rollback).

**Restricted receipt visibility: a working default, not an owner decision.** This is the one place
that states the rule; `restrictedAccess` in `LegalInboxResource.kt` implements it, and changing it
means changing those two. In the legal inbox a receipt triaged as restricted is visible only to:

1. a holder of `legal:restricted` without an admin elevation. No realm role carries it yet, so today
   this admits nobody;
2. `ROLE_LEGAL_COUNSEL` and `ROLE_LEGAL_SUPERVISOR`, until a realm role carries that permission;
3. the person who triaged it as restricted: the same token `sub`, while holding
   `ROLE_LEGAL_INTAKE` directly. Receipts triaged before the `sub` was recorded do not qualify.

An elevation suspends rules 1 to 3, including directly held clearance. Triage under one
records no triager. Only the server-side record of a restricted request approved by another ADMIN
for the receipt's sole case permits a restricted read. An ordinary elevation, READ or WRITE,
sees no restricted receipt. The inbox path records the receipt id when present. Its `case_id`
is empty and the approved `scope_case_id` remains in the chain, including on list requests.

## Open questions

1. ~~**Tipping-off and AML scopes (owner decision).** Should an elevation ever reach
   `legal:restricted` or AML-sourced restrictions?~~ Resolved by the owner on 2026-12-18: include
   them, under the separate restricted scope of D7 (explicit flag, second approver in every
   environment, 30-minute TTL, critical alert, per-request audit).
   The owner should also confirm or replace the D7 rule for who sees a restricted receipt; only the
   approved-restricted-elevation exception in it follows from this decision.
2. ~~Should the log also be forwarded into audit-service's ADR-0133 chain?~~ Resolved by D4:
   every post-V14 commitment is chained and watermarked there; legacy chains without an exact
   independent watermark deliberately fail verification rather than being silently blessed.
3. ~~**How wide is one restricted approval?**~~ Resolved by the owner on 2026-12-28:
   one named case under D7. Shared or unlinked evidence, court notifications and
   unmatched obligations remain outside this approval.

## Alternatives considered

- **Temporary Keycloak role grant with a scheduled revoke.** Rejected: the role lives in the IdP,
  is inherited by every token minted until revoke runs, survives a failed revoke job, and cannot
  carry the reason or ticket into each OPA decision.
- **A signed short-lived elevation token sent by the browser.** Rejected for slice 1: it needs a
  signing key distributed to every verifying service and revocation is only by expiry; a server
  record is revocable at once ("End now") and lives next to the data it unlocks. Reconsidered for
  slice 2 and rejected again: asking legal-process keeps revocation immediate and one audit chain.
- **Give ADMIN the legal roles permanently in the sandbox realm only.** Rejected: no reason, no
  ticket, no expiry, no per-request audit, and the realm template then differs between
  environments in a way nothing checks.

## Consequences

**Positive**
- Debugging and repair no longer require standing legal access; every use is explainable from one
  table.
- The production posture of ADR-0397 D5 is unchanged and now gate-protected.

**Negative**
- READ scope is enforced by OPA. Services refuse to start with elevation enabled and
  `AUTHZ_ENFORCE=false`, because advisory authorization would allow a READ elevation to write.
- One extra indexed query per ADMIN request in legal-process while the flag is on.
- Every administrator can read the case UUID, reason and ticket of a pending restricted request. The
  form and the API description ask for text that names no case, person or authority. Nothing enforces it.
- "A different admin" means a different token `sub`. One person with two administrator accounts can
  request and approve alone; only account governance prevents that.
- The restricted scope (D7) lets one administrator, with a second one's approval, read one approved
  tipping-off case for up to 30 minutes. That residual risk is accepted by the owner and is bounded by the
  approval, the TTL, the critical alert and the per-request audit, not eliminated.
- account-service and balance-service depend on legal-process for this. With the flag on, every
  ADMIN request there costs one extra call, and one under an ordinary grant costs two, each with a short timeout.
  While legal-process is down nobody can elevate there, and a request already verified as elevated
  gets 503. An elevated admin's ordinary requests take the same path; ending the elevation restores
  them.

**Neutral**
- Gates `admin-elevation-prod-disabled` and `admin-elevation-actions`, enforced.

## Delivery check

- `python3 .github/scripts/check-admin-elevation-prod-disabled.py` exits 0 on `main`.
- `opa test openbank-libs/governance/policies openbank-infra/opa/policies openbank-infra/gitops/components/legal-process/legal_process_rest_ext*.rego`
  passes, including `test_expired_elevation_is_denied`, `test_machine_can_never_request_elevation`
  and the D7 `test_restricted_*` cases (denied without the flag, without approval, after 30 minutes,
  to machines and without a case UUID). Legal Process must also prove the link to that case.
- `git grep -l AdminElevationAugmentor -- 'openbank-*/src/main'` lists legal-process, account-service
  and balance-service.
- `ls pacts/openbank-{account,balance}-service-openbank-legal-process-service.json` finds both, and
  `LegalProcessElevationPactFolderProviderVerificationTest` replays their elevation calls.

## Compliance impact

- PCI DSS: not applicable — no cardholder data is in the legal-process scope this ADR touches.
- DORA: not applicable — no ICT incident or third-party process changes.
- GDPR: access to personal data in legal cases becomes time-boxed and logged per request, which
  supports the bank's accountability for that access.
- PSD2: not applicable — no payment-service user interface changes.
- CNB: not applicable — no prudential or reporting obligation changes.

## References

- ADR-0397 D5, ADR-0399, ADR-0224, ADR-0268, ADR-0133
- `openbank-legal-process-service/src/main/kotlin/com/openbank/legalprocess/elevation/`
