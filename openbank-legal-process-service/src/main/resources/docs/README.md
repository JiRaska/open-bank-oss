# openbank-legal-process-service

Intake of legal-process documents delivered to the bank's Czech data box (ISDS), an operator
review queue, four-eyes **replies** to the authorities that asked (cooperation duty: courts,
executors, police, tax and customs administrations, insolvency administrators), and four-eyes
**restriction effects** of enforcement and insolvency instruments, projected into the ledger
restriction fence and the shared restriction snapshot topic (ADR-0397 D2/D5). It never freezes an
account and never posts.

## Flow

```mermaid
flowchart LR
  isds["ISDS ws1 (SOAP over TLS)"] -->|"list, signed download, signed delivery info"| poll["Mailbox poll (every 5 min)"]
  poll -->|"verify CMS signature and timestamp"| verifier["Signature verifier"]
  verifier --> store[("PostgreSQL: originals, checks, delivery versions")]
  recon["Daily reconciliation (90 days)"] --> poll
  operator["Legal staff"] -->|"OIDC token, legal role"| api["Review API /api/v1/legal-inbox"]
  api -->|"mailbox-scoped read, audited"| store
```

## Legal cases and instruments

The `/api/v1/legal-cases` API records legal cases and complete, unverified instrument snapshots for
human review. It supports these operations:

| Operation | Endpoint |
|---|---|
| Create a case with its first instrument revision | `POST /api/v1/legal-cases` |
| List visible cases, using an `offset` query parameter | `GET /api/v1/legal-cases` |
| Read one case | `GET /api/v1/legal-cases/{caseId}` |
| Assign a case | `POST /api/v1/legal-cases/{caseId}/assignment` |
| Add an instrument revision | `POST /api/v1/legal-cases/{caseId}/instruments/{instrumentId}/revisions` |
| Read the case, instrument and audit timeline | `GET /api/v1/legal-cases/{caseId}/timeline` |

All operations require one of `ROLE_LEGAL_OFFICER`, `ROLE_LEGAL_COUNSEL` or `ROLE_LEGAL_SUPERVISOR`.
Only a human legal officer or supervisor may create, assign or revise. Restricted cases additionally
require `legal:restricted`; without it they are absent from lists and detail or timeline reads return
404. Durable case and instrument identifiers use UUIDv7.

Assignment and instrument revision requests carry `expectedRevision`. A stale or changed concurrent
write returns 409. Repeating the immediately following revision with the same digest is an idempotent
replay and does not append another revision. Case and instrument rows are locked while their next
revision is written, and readers take the corresponding lock so a detail or timeline observes one
committed state.

Flyway V8 creates the case, instrument, append-only revision and audit tables. Every create, list,
detail, assignment, instrument revision and timeline operation writes its audit row in the same
transaction as the business operation. Revision and audit history rejects update, delete and truncate.

For a case or instrument revision based on an incoming ISDS message, send the inbox receipt UUID
as `instrument.evidenceReceiptId`. The service reads the append-only signed intake originals from
the configured mailbox, rechecks their intake digest, then records the canonical receipt reference
and message SHA-256 in the instrument revision. An incoming message can be linked before any reply
is sent. To use an existing WORM object, send `evidenceReference` and `evidenceDigest` together.
The case API accepts one evidence source per request.

Receipt classification and case linking lock the same receipt row. A restricted receipt requires
`legal:restricted` and a restricted case. A case also inherits the restriction when any receipt
linked in its instrument history is later classified as restricted. That case and its restriction
effects are then hidden from readers who lack `legal:restricted`.

The receipt link uses the existing append-only stores and requires no data migration. Existing
restriction proposals and confirmed terms retain the tipping-off class pinned when their
restriction was created, including after a later receipt reclassification. A newly proposed
restriction on an inherited-restricted case starts with `tippingOff = RESTRICTED`.

**Boundary:** this API has no money effects: it does not freeze an account, post a transaction or
assert a legal application time. Every instrument revision remains `REVIEW_REQUIRED`; this API never
marks an instrument `VERIFIED`. Evidence references, digests and jurisdiction-pack revisions bind the
snapshot for later human review; they do not themselves verify the evidence.

## Replies to authorities

```mermaid
flowchart LR
  officer["Legal officer"] -->|"draft: legal basis, disclosed fields, PDF/A or ZFO"| draft[("Draft (immutable content)")]
  draft -->|"recipient pinned to the verified inbound sender box"| draft
  approver["Legal approver (not the maker)"] -->|"approve version + content digest"| outbox[("Outbox row, same transaction")]
  outbox -->|"lease claim, no DB connection during the call"| sender["Reply sender (every minute)"]
  sender -->|"search sent messages by sender ident first"| isds["ISDS CreateMessage"]
  sender -->|"request bytes, signed sent message, delivery info, inbound original"| worm[("WORM evidence store")]
  isds -->|"dmID, signed delivery info"| sender
```

- **Triage first.** Intake or counsel classifies each receipt (`POST
  /api/v1/legal-inbox/{id}/classification`): restricted or not, and which legal bases a reply may
  cite. No triage, no draft. The maker cannot choose a basis outside it or lower its restricted
  class, and the person who triaged cannot draft the reply.
- **Need-to-know.** Each draft records the legal basis of the request (Act 21/1992 s.38(3)
  exceptions and the authority's procedural act) and the categories of data its attachments
  disclose. A category outside the basis is refused. The basis-to-category map is an engineering
  default pending counsel review (see the open questions below).
- **Tipping-off.** Criminal-proceedings and financial-intelligence bases always produce a
  `restricted` reply, which cannot be lowered. Without the `legal:restricted` clearance
  (legal-orders operating model (PR #17943) D5) a restricted reply does not exist: 404, absent from lists and counts.
  The same holds for drafting a reply to a restricted receipt. Who may see a
  restricted receipt in the inbox is the rule in ADR-0406 D7; an admin elevation never does, except
  a read approved by a second administrator for the only case linked to that receipt. The approval
  lasts at most 30 minutes and each use is audited.
- **Recipient.** The ISDS box id of the verified sender of the inbound message. Unverified
  inbound ⇒ no recipient; only a supervisor may name a box, with a reason, audited.
- **Four eyes.** The approver approves the exact content digest they reviewed; the maker, a
  machine identity (`service-account-*`) or a stale version is refused, in the application and
  again by database constraints.
- **Who counts as the same person.** Triage, replies and restriction revisions store the username
  and the token `sub`, which stays the same when an account is renamed and is never shown. Either
  match means the same person. A step stored without a `sub` (before migration V19) cannot be
  approved or confirmed: withdraw and redraft the reply, triage the receipt again, or propose the
  next restriction revision. An older triage that is no longer the newest one still excludes its
  person, by username if nothing else was stored.
- **Exactly once.** The approval writes an outbox row. The sender claims it with a lease, stores
  the exact request bytes as evidence, records `STARTED`, calls ISDS, records the dmID. Before
  any retry it searches the bank's sent messages for the reply's `dmSenderIdent`, so a send whose
  response was lost is recovered, not repeated.
- **Failed sends are visible.** When the outbox gives up, the sender searches ISDS once more; if
  no copy was accepted the reply becomes `SEND_FAILED` (its own state, never a kind of `SENT`),
  stays in the open-reply queue and raises `LegalReplySendFailed`. A legal supervisor requeues it
  with a reason (`POST /api/v1/legal-replies/{replyId}/requeue`). A replacement court notice
  can be drafted from its obligation and prevents requeue of the superseded notice.
- **Evidence.** Request bytes, the signed sent message, every delivery receipt and the inbound
  original are written once to the evidence store with a retention date
  (`legal.reply.retention-years`, default 10). PRODUCTION uses S3 Object Lock in COMPLIANCE
  mode; the Postgres store (append-only triggers) is for local use and is refused for PRODUCTION
  sending. Act 499/2004 (records management) does not apply to banks; this is a retention
  policy, not a filing service.
- **Deadline.** The authority's own date, else the CZ jurisdiction pack (`disclosure-scope`
  rule), else `legal.reply.default-due-days`. Not shifted for weekends or holidays.

## Protected-account court notifications (o.s.ř. §304c(1))

```mermaid
flowchart LR
  account["account-service outbox"] -->|"ProtectedAccountEstablished / ...DuplicateDetected"| consumer["Court-notification consumer"]
  consumer -->|"unreadable or failed write"| dlq[("DLQ topic")]
  consumer -->|"one per verified, attested court"| obligation[("Obligation (due date)")]
  consumer -->|"no court found"| unmatched[("UNMATCHED placeholder")]
  unmatched -->|"sweep: a court notice is attested later"| obligation
  officer["Legal officer"] -->|"draft notice (PDF/A)"| reply[("Reply draft, recipient pinned")]
  obligation --> reply
  reply -->|"four eyes, outbox, ISDS"| delivered["Delivered (ACCEPTED or FICTION)"]
```

- **Trigger.** account-service publishes the two events on `openbank.accounts.account.created`.
  The consumer (group `openbank-legal-process-service`) ignores every other type, is idempotent on
  the event id and on (request, kind, other account), records nothing for synthetic traffic, and
  dead-letters a record it cannot read.
- **Courts.** The senders of court notices that intake attested for the debtor, whose signature
  verified and that are younger than `legal.court-notification.notice-max-age-days` (1095): one
  obligation per distinct court data box. None ⇒ one durable `UNMATCHED` obligation that the
  15-minute sweep re-matches once such a notice is attested.
- **Deadline.** Duplicate: the event's `courtsNotifyBy` (discovery + 7 days). Establishment:
  `establishedOn` + `legal.court-notification.established-days` (7, engineering default).
- **The notice is a reply.** `POST /api/v1/legal-court-notifications/{id}/notice` drafts it to the
  verified court box with the obligation's date (`dueSource=STATUTORY`), court basis only, no
  recipient override and no requested date. Approval, withdrawal and sending are the reply
  endpoints and invariants above. One live notice per obligation (409).
- **Closing.** Only an ISDS delivery `ACCEPTED` or `FICTION` discharges an obligation. A notice
  reported `UNDELIVERABLE`, or still pending after `legal.court-notification.redraft-after-days`
  (30), shows `UNDELIVERED` and may be redrafted.
- **Escalation and alerts.** The sweep escalates each overdue obligation once.
  `LegalCourtNotificationOverdue` (critical), `LegalCourtNotificationUnmatched` (open unmatched
  duties) and `LegalCourtNotificationEventMalformed` (dead-lettered events) page legal.
- **Restricted.** An obligation on a receipt triaged restricted does not exist without
  `legal:restricted`; metrics carry counts only. An `UNMATCHED` duty has no court notice and so no
  mailbox; it reveals that the debtor holds a protected account, so it appears only in
  `GET /api/v1/legal-court-notifications/unmatched`, to a supervisor or counsel holding
  `legal:restricted`, never in the per-court list. A single-case elevation cannot read either list
  because the trigger cannot establish the case that owns the obligation.

## What is trusted

- A signed original is **VERIFIED** only when its CMS signature is intact, its signer has a
  signing key usage, chains to the configured ISDS trust anchors and, when pins are configured,
  matches a pinned signer fingerprint. An attached RFC 3161 timestamp must verify too. Revocation
  is not checked; the recorded reason says so (`VERIFIED_NO_REVOCATION_CHECK`).
- Unverified content is never parsed. Its extraction is `MANUAL_REVIEW` with no metadata, and it
  never changes the legal delivery state.
- PRODUCTION refuses to start without trust anchors and signer pins.

## Legal delivery

Delivery info is re-fetched every 6 hours until final and every version is kept. The delivery
basis is `ACCEPTED` (login before the fiction), `FICTION` (10 days after delivery to the box,
Act 300/2008 Sb. §17(4), counted in Prague time, not shifted for weekends or holidays),
`UNDELIVERABLE` or `PENDING`. Whether this service's automated download itself counts as
acceptance is an open legal question and is not decided in code.

## Access

| Endpoint | Roles |
|---|---|
| List, detail, run history | any of `ROLE_LEGAL_INTAKE`, `_OFFICER`, `_APPROVER`, `_COUNSEL`, `_SUPERVISOR` |
| Download originals, extract | `ROLE_LEGAL_INTAKE`, `_OFFICER`, `_COUNSEL`, `_SUPERVISOR` |
| Assign to a team | `ROLE_LEGAL_INTAKE`, `_SUPERVISOR` |
| Read replies and their attachments | `ROLE_LEGAL_OFFICER`, `_APPROVER`, `_COUNSEL`, `_SUPERVISOR` |
| Draft and withdraw a reply | `ROLE_LEGAL_OFFICER`, `_SUPERVISOR` (supervisor alone may override the recipient) |
| Read court-notification obligations | `ROLE_LEGAL_OFFICER`, `_APPROVER`, `_COUNSEL`, `_SUPERVISOR` |
| Draft a court notice | `ROLE_LEGAL_OFFICER`, `_SUPERVISOR` (never a recipient override) |
| Read unmatched (no known court) duties | `ROLE_LEGAL_SUPERVISOR`, `_COUNSEL`, plus `legal:restricted`. Unavailable during a case elevation. |
| Triage a receipt | `ROLE_LEGAL_INTAKE`, `_COUNSEL` |
| Approve a reply | `ROLE_LEGAL_APPROVER`, never the reply's maker, never a service account |
| Attest a court notice to a debtor | `ROLE_LEGAL_INTAKE`, human staff only, with `expectedRevision` |
| Verify court-notice evidence internally | only named `service-account-openbank-account` with `ROLE_API` |
| Anything restricted | additionally `legal:restricted` |

Visible mailboxes are set by `legal.inbox.mailboxes`. Every read is audited in the same
transaction. The deployed OPA bundle enforces `legal.inbox.court-notice.attest` separately from
`legal.court-notice.verify`; holding the intake role does not let a machine attest.

The internal verification response contains no evidence content. `VERIFIED` includes an opaque
`v1:<sha256>` evidence version over the receipt, latest signature check, attestation, review state
and requested court/debtor tuple. UNVERIFIED has no usable version. Account-service repeats this
query at approval and OPENING resume; outages are retried by the operator after recovery.

## Contract-test compilation

The `providerPactTest` task uses a separate Kotlin compilation for the provider tests. Its
`compileProviderPactTestKotlin` task declares main output classes as friend paths, matching the
ordinary test compilation, so provider tests can use main's `internal` ISDS fixtures without
making those fixtures public.

## Time-limited administrator elevation (ADR-0406)

Human administrators can use these endpoints where the sandbox feature is enabled.

| Operation | Endpoint |
| --- | --- |
| Read feature availability, approval policy and grant lifetime | `GET /api/v1/admin-elevations/config` |
| Read the caller's current request or grant | `GET /api/v1/admin-elevations/current` |
| Request specific legal roles and read or write access, with a reason and ticket | `POST /api/v1/admin-elevations` |
| Approve another administrator's request where approval is required | `POST /api/v1/admin-elevations/{elevationId}/approve` |
| Reject another administrator's pending request | `POST /api/v1/admin-elevations/{elevationId}/reject` |
| List requests waiting for a second administrator | `GET /api/v1/admin-elevations/pending` |
| End the caller's pending request or active grant | `POST /api/v1/admin-elevations/current/end` |

A request that nobody decides within 60 minutes expires: it leaves the list, and approving or
rejecting it returns 409. The sandbox grants ordinary requests without approval, so they
never appear in its list. Restricted requests always wait there for a second administrator.

### Restricted reads for one case (ADR-0406 D7)

Ordinary elevations keep their existing permissions. Omit `caseId` when `restricted` is false.
For restricted reads, include `restricted: true` and one `caseId` (UUID) in the request. A missing case
or a case on an ordinary request returns 400. A different administrator must confirm both values
as displayed in the pending request, even in the sandbox. Approval with a missing or different
acknowledgement returns 409. An older restricted request without a case cannot be approved.
A different case needs a new request.
The grant lasts at most 30 minutes. The form, inbox and banner show the case UUID.
Keep identifying details out of the reason and ticket.

A case grant permits reads only, even when the request specifies WRITE. Legal Process checks the case and all
relevant links to receipts, replies, attachments and restriction effects. Shared or unlinked evidence
is hidden. A court trigger alone cannot establish one case for a notification. Court notifications and
unmatched obligations therefore stay hidden. Mailbox run history is outside the scope too.
Lists apply the same checks before paging and counting.
After action authorisation a detail or download outside the case returns 404. Staff acting without
elevation keep their existing permissions.

Each admitted restricted request increments the counter for the critical alert. The audit hash chain binds
`scope_case_id` to the approved case even for a list. A separate `case_id` describes only a case
in the request path. It can be empty even on a permitted read.

account-service and balance-service verify and record **ordinary** elevations here through
`GET /api/v1/internal/admin-elevations/live` and `POST /api/v1/internal/admin-elevations/{elevationId}/uses`.
Only those service accounts can call them. A case grant gives no remote elevation. The lookup
returns 404 and the use is refused with 409. An outage prevents elevation in both services.

Before upgrading, end active grants and resolve all pending requests. Keep elevation disabled
until all readers enforce the single-case rule. Older replicas can treat the grant as global.
V18 does not assign a case to historical grants. Preserve the original evidence on rollback.

The expiry starts at grant. Application requests under an elevation require a live grant for the
authenticated caller and an audit entry before the resource handler runs. A revoked or expired
grant returns 403 at admission. An audit storage failure returns 503. The normal legal
authorization rules still apply after elevation admission.

## Observability

The Quarkus OpenTelemetry extension traces service requests. The blocking Agroal datasource also
sets `quarkus.datasource.jdbc.telemetry: true`, because JDBC spans are opt-in; this makes the SQL
operations inside request transactions visible in the same trace. The restriction-confirmation
trace contract covers the business update, both outbox writes, and the audit insert.

## Test JVM heap budget

The trace-contract IT boots a second Quarkus application in the forked test JVM. Fleet-wide
measurements on 2026-11-18 showed that the Gradle default ~512 MiB heap can be exhausted by this
second boot (ADR-0388), so `tasks.test { maxHeapSize = "2g" }` bounds this module's test JVM only;
it does not change the service's runtime memory. To re-measure, run the full
`:openbank-legal-process-service:test` suite, not only the trace-contract class.

## Operations

Runbook: `docs/runbooks/legal-process-alerts.md`. Configuration and invariants: the service's
`CLAUDE.md`.

## Restriction effects (ADR-0397 D2/D5)

An ENFORCEMENT or INSOLVENCY instrument can drive one or more account restrictions. An information
request never does.

```mermaid
flowchart LR
  maker["Officer or supervisor"] -->|"propose terms"| rev[("legal_restriction_revision")]
  checker["Approver or supervisor, not the maker"] -->|"confirm revision + contentSha256"| rev
  rev -->|"same transaction"| outbox[("legal_restriction_outbox: LEDGER, TOPIC")]
  outbox --> relay["RestrictionOutboxRelay (every 5s)"]
  relay -->|"PUT /api/v1/ledger/restrictions/{id} as openbank-legal-process"| ledger["ledger-service fence"]
  relay -->|"openbank.restriction.snapshots, key = restrictionId"| account["account-service standing projection"]
```

| Operation | Endpoint | Roles |
|---|---|---|
| List restrictions and projection status | `GET /api/v1/legal-cases/{caseId}/restrictions` | officer, approver, counsel, supervisor |
| Propose a HOLD (new or amended) or a RELEASE | `POST /api/v1/legal-cases/{caseId}/restrictions` | officer, supervisor |
| Confirm the proposed revision | `POST /api/v1/legal-cases/{caseId}/restrictions/{restrictionId}/confirmation` | approver, supervisor |

- **Four eyes.** The confirmer restates the revision and the `contentSha256` they reviewed, which
  covers every effect-driving field (scope, extent, disposition, legal kind, tipping-off class and
  the instrument revision). The proposer, or any `service-account-*`, cannot confirm (403); the
  table refuses it too. A proposal resting on an instrument revised since is refused (409).
- **Revisions.** Monotonic per restriction; a RELEASE is a tombstone revision and is final. The
  shared `RevisionGuard` runs at confirmation, and both receivers apply only a higher revision.
- **What leaves the service.** Schema v1 snapshot built from the shared `Restriction` type:
  `restrictionId`, `revision`, `source` (LEGAL), `legalKind`, `scope`, `disposition`, `amount`,
  `tippingOff`, `contentSha256` and, on the topic only, `watermark`. Never a reason code, case or
  authority reference, or party data. A restricted case forces `tippingOff = RESTRICTED`.
- **Effect pending.** `effectPending` stays true until the confirmed revision was delivered to both
  targets. Transient failures retry with backoff up to 15 minutes; a 4xx from the ledger (409
  CONFLICT) is terminal and alerts.
- **Identity.** Ledger calls use the dedicated Keycloak client `openbank-legal-process` (ROLE_API
  only; secret `OIDC_M2M_CLIENT_SECRET` from KV `keycloak/legal-process-service`). Without it the
  service boots, `openbank_legal_process_ledger_restriction_identity_configured` is 0 and the
  ledger lane is not attempted (fail closed).
  Keep the default outbound OIDC client disabled. Quarkus also binds the configured realm URL to
  that client, which otherwise requires its own client ID during startup. The named
  `ledger-restriction` client remains enabled and uses the same realm URL.
- **No enforcement yet.** The ledger's `openbank.ledger.restriction.legal-enforcement-enabled` stays
  `false` until Balance-funded permits exist (S2b), so an enrolled LEGAL restriction blocks nothing
  at the ledger today.

Metrics: `openbank_legal_process_restriction_outbox_pending{target}`,
`openbank_legal_process_restriction_outbox_oldest_age_seconds{target}`,
`openbank_legal_process_restriction_outbox_failed`, `..._delivered_total{target,outcome}`,
`..._retried_total{target}`. Alerts: `LegalRestrictionEffectPending`,
`LegalRestrictionProjectionRefused`, `LegalRestrictionIdentityMissing`.
Config: `legal.restriction.relay.enabled` (default true), `legal.restriction.relay.every` (5s).

### KPIs (ADR-0397 D8)

Measured from the database at startup and every 5 minutes, never seeded, 0 for an empty queue:
backlog count and oldest age per stage (`unclassified`, `reply_draft`, `reply_approved`), open
replies due within two days, extraction outcomes (straight-through rate) and revised
instruments (correction rate). Labels are closed enums only; restricted rows are counted inside
the same aggregates (tipping-off). Heartbeat: `workflow="legal-kpi-measure"`. Alerts:
`LegalReplyDeadlineAtRisk`, `LegalIntakeUnclassifiedAged`, `LegalKpiMetricsAbsent`.
Served-to-applied latency and restrictions left after case discharge follow once this service
emits restrictions.
