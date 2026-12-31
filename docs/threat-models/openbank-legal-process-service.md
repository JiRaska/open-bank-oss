<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-legal-process-service

- **Date:** 2026-12-03
- **Status:** Lightweight STRIDE (ADR-0030 D2). Not a money-path service: it records and reviews
  incoming legal documents and publishes no legal effect (no freeze, no posting).
- **Purpose:** intake of legal-process documents (enforcement orders, court and authority
  correspondence) delivered to the bank's Czech data box (ISDS), with an operator review queue.

## 1. Data flow

```
[ISDS ws1 (HTTPS, SOAP)] <--list / signed download / signed delivery info-- [legal-process-service] --JDBC--> [Postgres]
[operator (admin UI)] --OIDC bearer--> [legal-process-service REST] --OPA sidecar--> allow/deny
```

- **Trust boundaries:** ISDS → service (TLS; client certificate in PRODUCTION, password only on the
  public test environment); operator → service (OIDC audience-bound token, role + mailbox grant,
  OPA `@Authorize`); service → Postgres.
- **Assets:** signed originals (personal data of debtors, case data — `restricted`), signed delivery
  info (legal delivery evidence), the ISDS credential / client key, the review audit trail.

## 2. STRIDE

| Threat | Control |
|---|---|
| **S**poofed ISDS message (forged sender/content) | CMS signature verified against configured ISDS trust anchors (PEM bundle from the deployment, never the repo); RFC 3161 timestamp verified when present; result persisted per artifact (`legal_isds_signature_check`). Unverified content is never parsed: extraction yields `MANUAL_REVIEW` with no metadata. No trust anchors ⇒ everything UNVERIFIED (fail closed). |
| Spoofed operator | OIDC with `audience` pinned; ADR-0397 D5 legal staff roles (read: any of INTAKE/OFFICER/APPROVER/COUNSEL/SUPERVISOR; evidence and extraction: INTAKE/OFFICER/COUNSEL/SUPERVISOR; assignment: INTAKE/SUPERVISOR); mailbox scope from deployment config `legal.inbox.mailboxes` (D5 has no per-mailbox role); OPA `@Authorize` (`legal.inbox.*` actions) on every endpoint (advisory until shadow window ends). |
| **T**ampering with stored evidence | Originals stored byte-for-byte; delivery-info versions and signature checks are append-only (DB triggers reject UPDATE/DELETE); digest-keyed duplicate/conflict detection at intake. |
| **R**epudiation | Every read audited: receipt reads/downloads/extract/assign in `legal_inbox_audit`, list and run-history reads in `legal_inbox_access_audit`, all in the read's own transaction. |
| **I**nformation disclosure | Responses `Cache-Control: no-store`; mailbox scoping in SQL; logs carry the mailbox key, run id and failure kind only — never a message id, subject, sender or body. |
| **D**enial of service | 40 MiB response cap, 25 MiB original cap, XML parser with DTDs/external entities disabled, 8 KiB request body cap; discovery pagination with window halving so a busy mailbox slows but never stops intake. |
| **E**levation | PRODUCTION polling requires an explicit switch AND certificate auth AND a non-`test-` mailbox key, validated at startup (`@Startup`); secrets only from Optional config/env. |

## 2a. Outbound replies (cooperation with authorities)

Flow: officer drafts → approver approves (outbox row, same transaction) → sender worker →
ISDS CreateMessage → signed sent message and delivery receipts → write-once evidence store.
Assets: the disclosed banking-secrecy data itself, the recipient box id, the approval, and the
evidence of what left the bank.

| Threat | Control |
|---|---|
| **S**poofed recipient (reply goes to whoever forged the request) | Recipient = `dbIDSender` of the VERIFIED inbound original only. Unverified ⇒ no recipient; supervisor override needs a reason and is audited (`RECIPIENT_OVERRIDE`). |
| Self-approval / machine approval | `ReplyRules.approver` in the approval transaction under the row lock, AND table CHECKs (`approver_subject <> maker_subject`, `NOT LIKE 'service-account-%'`). Holding officer and approver roles at once does not help (HTTP test). |
| **T**ampering between review and send | Approver submits the `content_sha256` they reviewed; content columns are frozen by trigger `legal_reply_guard`; the stored digest is recomputed at approval; attachments re-hashed before send. |
| Evidence tampering / deletion | Request bytes, signed sent message, delivery receipts and inbound original are written once (`EvidenceObjectStore`): S3 Object Lock COMPLIANCE with conditional writes in PRODUCTION (bucket lock verified at startup), append-only + no-TRUNCATE triggers in Postgres. A signed sent copy that fails verification or names another dmID is kept aside and never recorded as the copy. |
| **R**epudiation of what was sent | Exact CreateMessage request stored before the call and hashed into the `STARTED` attempt; signed sent message and receipts kept; every read/write in `legal_reply_audit`. |
| Maker chooses a convenient basis or drops the tipping-off class | Triage (`legal_receipt_classification`, intake or counsel, append-only) sets `restricted` and the allowed bases per receipt. Unclassified ⇒ no draft. The draft basis must be allowed; restricted is inherited and only raisable; the classifier cannot draft on their own triage; approval re-checks the latest triage (`RECLASSIFIED`). The database refuses lowering a restricted receipt and an unrestricted triage naming a criminal/FIU basis. |
| **I**nformation disclosure beyond the legal basis | Declared disclosure categories must be inside the basis allow-list (`LegalBasis`); refused otherwise. |
| Tipping-off (criminal / FIU requests) | Those bases force `restricted`, which cannot be lowered (CHECK + trigger). Without `legal:restricted` a restricted reply is a 404 and absent from lists; metrics carry counts only, no basis tag. |
| Duplicate disclosure (sent twice) | Outbox + row lease (SKIP LOCKED), no DB connection across the call; before any retry the sent-message list is searched for `dmSenderIdent`; a truncated or ambiguous scan is PROTOCOL (unknown) and parks the row, never resends; `LegalReplyDuplicateSend` pages. |
| **D**enial of service | 16 MiB request body (10 MiB decoded attachments, 20 files), PDF/A or ZFO only. |
| **E**levation | PRODUCTION sending requires certificate auth, a non-test mailbox and the S3 Object Lock backend (`@Startup`). |

## 2b. Protected-account court notifications (o.s.ř. §304c(1), #18099)

A Kafka consumer (`court-notification-events-in`, group `openbank-legal-process-service`, mTLS
KafkaUser with Read on `openbank.accounts.account.created`, Write on its own DLQ and, for §2c only,
on `openbank.restriction.snapshots`) turns
`ProtectedAccountEstablished` / `ProtectedAccountDuplicateDetected` into one obligation per court.

| Threat | Control |
|---|---|
| Spoofed or replayed event creates notices | Topic Write is account-service only (its KafkaUser); idempotent on `ce-id` AND on (request, kind); a notice still needs a human maker and a different human approver before anything leaves. |
| Notice sent to the wrong box (misdirected banking secret) | The recipient is the `dbIDSender` of a court notice whose CMS signature VERIFIED and which legal intake ATTESTED for that debtor; resolved by the existing reply path, no override on this endpoint (400). |
| Synthetic traffic reaches a real court | An ADR-0252-tainted record is recorded with no obligation. |
| Lost obligation (consumer fails, or no court known) | Rethrow -> explicit DLQ topic (`LegalCourtNotificationEventMalformed`); no court ⇒ durable UNMATCHED obligation, measured gauge + `LegalCourtNotificationUnmatched`, re-matched by the sweep. |
| Obligation stuck on a failed delivery | UNDELIVERABLE or pending past `redraft-after-days` reopens it for a new four-eyes notice; it still counts as overdue. |
| Missed statutory date | Measured overdue gauge + `LegalCourtNotificationOverdue` (critical), once-only `escalated_at`, sweep liveness. Discharged only by ISDS delivery (ACCEPTED/FICTION), never by "sent". |
| Tipping-off | Obligations on a receipt triaged restricted are invisible (404) without `legal:restricted`; metrics carry counts only. UNMATCHED duties (no receipt, so no mailbox scope) never appear in the per-court API; a separate action `legal.court-notification.unmatched.read` (supervisor/counsel) plus `legal:restricted` is required. |
| Tampering with evidence | Trigger, obligation, link and audit tables are append-only (obligation: only `escalated_at`, set once), no TRUNCATE; the notice itself is a WORM-archived reply. |

Gaps: the court set is "attested, verified court notices for the debtor" younger than an age
limit — an enforcing court that never sent one through ISDS is not found (an UNMATCHED duty only
when there are none at all), and a court whose proceedings ended inside the window is still
notified (no termination signal is modelled). The establishment notice's 7-day deadline is an engineering default awaiting counsel.

## 2c. Restriction effects projected to the ledger fence and the snapshot topic (ADR-0397 D2/D5, #16324)

This section changes the status line above: the service now PROJECTS a legal effect. It still
decides nothing on its own: an officer/supervisor proposes complete terms, a DIFFERENT
approver/supervisor confirms their digest, and only the confirming transaction writes the outbox.
The ledger blocks nothing on a LEGAL restriction until its `legal-enforcement-enabled` flag is
switched on with Balance-funded permits (S2b); until then the projection is staged, not enforcing.

Flow: maker `POST /api/v1/legal-cases/{caseId}/restrictions` → checker
`POST …/restrictions/{id}/confirmation` (revision + `contentSha256`) → `legal_restriction_outbox`
(LEDGER + TOPIC rows, same transaction) → `RestrictionOutboxRelay` → `PUT
/api/v1/ledger/restrictions/{id}` as Keycloak client `openbank-legal-process` (ROLE_API only) and
`openbank.restriction.snapshots` (KafkaUser `legal-process-service`, shared with §2b; Write only on
this topic; account-service is the only reader).

| Threat | Control |
|---|---|
| **S**poofed projector (another identity enrols accounts in the fence) | `ledger_rest_ext.rego` admits `ledger.restriction.apply` for `service-account-openbank-legal-process` only, bound to its client id (`machine_named`); rego tests deny the shared client, Balance, other service accounts, staff, a human named like the account, and a token with another client id. The named oidc-client `ledger-restriction` is selected by `LedgerRestrictionClient` alone. |
| Self-confirmation / machine confirmation | Maker ≠ checker in the confirm transaction under the restriction row lock, AND table CHECKs (`confirmed_by <> proposed_by`, `NOT LIKE 'service-account-%'`); the domain refuses a `service-account-*` maker too. OPA vetoes every machine on `legal.restriction.*`. |
| **T**ampering between proposal and confirmation | The checker submits the digest they reviewed; every effect-driving field (scope, extent, disposition, legal kind, tipping-off class, instrument revision) is covered; a trigger freezes the terms and allows the confirmation columns to be set once. A proposal resting on an instrument revised since is refused. |
| Replay / reordering / an old release lifting a newer hold | Revisions are monotonic per restriction; the confirm step runs the shared `RevisionGuard` against the last confirmed revision; both receivers apply only a higher revision (ledger answers STALE/DUPLICATE with 200, CONFLICT with 409). A RELEASE is a tombstone revision, and a released restriction is final. |
| **R**epudiation | Proposal and confirmation subjects and instants are stored on the append-only revision row; `PROPOSE_RESTRICTION`, `CONFIRM_RESTRICTION` and `READ_RESTRICTIONS` land in `legal_case_audit` in the same transaction. |
| **I**nformation disclosure (need-to-know, tipping-off) | The wire snapshot is built from the shared `Restriction` type, not the case: no reason code, case or authority reference, party name or representation ref. A restricted case forces `tippingOff = RESTRICTED`. Topic ACL: Write for legal-process, Read for account-service only. Restricted cases are invisible (404) without `legal:restricted`. **Gap:** ADR-0397 D2 says the stripped stream omits `source` and `legalKind`; the in-tree consumer (account-service schema v1) requires both, so they are carried. CRIMINAL_SEIZURE is not modelled here yet, so the kind on the wire is ENFORCEMENT or INSOLVENCY only. |
| **D**enial of service (effect never projected) | Outbox rows survive any outage; leased in a short transaction, no JDBC connection across a call; exponential backoff to 15 min; `LegalRestrictionEffectPending` pages at 15 min, `LegalRestrictionProjectionRefused` on any terminal 4xx, `LegalRestrictionIdentityMissing` when the credential is absent. |
| **E**levation (projection without credential falls back to another identity) | The secret ref is optional; without it `LedgerRestrictionIdentity` (`@Startup`) exports 0 and the relay does not attempt the ledger lane at all (IT asserts no token request and no ledger call). |

Blast radius of a leaked `openbank-legal-process` secret: the holder can enrol or release fence
entries for arbitrary accounts (today without effect, flag off; after S2b it would require Balance
permits on a covered pocket, i.e. block debits). It grants no posting, permit or journal action.
Rotation: Keycloak secret + KV `keycloak/legal-process-service` by the ExternalSecret's
`open-bank.tech/rotation-deadline`.

## 2d. Time-limited admin elevation (ADR-0406)

| Threat | Control | Evidence |
| --- | --- | --- |
| A caller assumes another administrator's grant or gains a legal role from browser data | The server binds the database grant to the authenticated human administrator's token subject. Only the server-created identity attribute supplies elevation details to policy. | `AdminElevationHttpTest`, `AdminElevationAttributesTest` |
| An elevated request proceeds when policy data is absent or invalid | Policy checks the required elevation configuration and validates the granted roles, scope and expiry before admitting application actions. The existing administrator lifecycle authorization covers ending a grant. | Shared and Legal Process OPA policy tests |
| A READ elevation writes because OPA is advisory | Startup refuses an enabled elevation unless the authorization interceptor enforces decisions. | `AdminElevationBootTest`, `AdminElevationSettingsTest`, `rest_test.rego` |
| An elevated request proceeds using a stale grant after revocation or expiry | Admission confirms the current grant and records its audit event in the same transaction, serialized with revocation. A failed eligibility check refuses the request before the resource handler. | `AdminElevationStoreTest`, `AdminElevationHttpTest` |
| An administrator keeps an elevated capability active in production | The feature defaults off. With it on, the service refuses to start unless the deployment label is exactly `sandbox`, and refuses production ISDS configuration. The manifest guard makes any change to the flag, the label or the boot check visible in review. | `AdminElevationBootTest`, `AdminElevationSettingsTest`, `admin-elevation-prod-disabled`, `AdminElevationDisabledHttpTest` |
| An elevation reaches an action nobody has decided on | Every action is listed as READ, WRITE or excluded. The policy refuses an elevated request for an unlisted one unless the same person may perform it without the elevated roles; the build fails for the same gap. | `rest_test.rego` (`test_elevation_unclassified_action_is_denied`, `test_elevation_own_grant_ignores_the_elevated_role`), `admin-elevation-actions` |
| An elevated administrator approves a reply they drafted | The service compares the approver with the drafter for every approval, whichever role or elevation either step used. | `ElevatedReplyApprovalHttpTest` |
| The sandbox manifest directory is reused for another cluster and brings elevation with it | **Not prevented by a technical control.** The flag, the label and approval-off sit in the one shared component, so the boot check is satisfied there too. A comment beside the settings and ADR-0406 D5 require moving or removing them first; the Argo CD application review is the control. | ADR-0406 D5 |
| An elevated admin, or legal staff without clearance, learns of a tipping-off restricted receipt | A restricted elevation only admits reads of receipts tied exclusively to the approved case. The service checks the whole instrument history, including later links or reclassification. A missing, shared or out-of-scope receipt returns 404 and contributes nothing to pages or counts. Ordinary staff keep the D7 visibility rules. | `RestrictedReceiptHttpTest`, `AdminElevationRestrictedInboxHttpTest`, `LegalReplyHttpTest` |
| An elevated request refused by `@RolesAllowed` leaves no trace, since that check precedes the audit filter | The authorization-failure event records the attempt after the refusal. Best effort: nothing was served, so a failed write is logged. | `AdminElevationHttpTest` |
| A rolled-back append or a late redelivery stops the external audit anchor | The sequence is the locked head plus one. audit-service keeps each accepted link, ignores an exact redelivery at any position and refuses a different one (dead-letter alert). | `AdminElevationStoreTest`, audit-service `AdminElevationAnchorIT` |
| Tipping-off under elevation: an administrator learns of, or reveals, a criminal seizure, an AML-restricted case or an unmatched court notification (ADR-0406 D7) | The stored grant binds one UUID for at most 30 minutes. Legal Process verifies the case for each direct read and derives it for replies, attachments and restriction effects. Neither a court trigger nor a shared receipt proves a unique link. Court notifications, unmatched duties and mailbox-wide run history stay hidden. Filter before pagination, counts and downloads. Both remote routes refuse the scoped grant for Account and Balance. Ordinary elevations still work. | `RestrictedClearanceHttpTest`, `AdminElevationRestrictedInboxHttpTest`, `AdminElevationRestrictedScopeTest`, `AdminElevationHttpTest`, `test_restricted_*` OPA tests, `LegalAdminElevationRestrictedInUse` promtool test |
| The tipping-off signal leaks through the alert or audit trail itself | The critical alert uses an unlabelled counter and static text. The hash chain includes the approved `scope_case_id` even on lists. `case_id` records only the case in the URL, if present. The access-controlled log holds the path and numeric offset, never the request body or result rows. | `legal_process_alerts_test.yaml`, `AdminElevationRestrictedScopeTest` |
| The restricted scope re-opens an excluded action that erases or changes data | The scope has one list, for reads. The policy ignores the whole list if an entry is not named as a read, and re-opens only an excluded action. The build fails if an entry is not excluded or is served by anything but GET or HEAD. | `test_restricted_never_reopens_an_excluded_erasure`, `test_restricted_list_reopens_only_excluded_reads`, `admin-elevation-actions` |
| The second administrator approves tipping-off access without knowing it | A different administrator must confirm both `restricted: true` and the exact `caseId` shown in the pending request. A missing or mismatched acknowledgement returns 409. A legacy grant without a case cannot authorise a read or be approved. | `AdminElevationRestrictedApprovalHttpTest` |

Residual risks of the restricted scope:

- **Mixed versions.** An older replica can interpret a single-case grant as global. End all grants
  and dispose of pending requests before upgrading. Keep elevation disabled across services until
  every reader enforces the binding. Keep legacy hash links intact and never invent a scope.
- **The approver inbox exposes the UUID, reason and ticket to administrators.** A UUID can
  identify a sensitive matter when combined with other knowledge. Keep names and case details out
  of free text and restrict access to the inbox and the audit log.
- **One person with two administrator accounts** can request and approve alone. The check compares
  token subjects; only account governance prevents it.
- **A list audit row records the authorised scope and offset, not the result set.** Admission
  does not prove which items the caller received. A later change to a link can narrow visibility.

## 3. Known gaps (follow-ups)

- **Restriction projection:** account ownership of an ACCOUNT/POCKET scope is not verified against
  the instrument's subject party here (only a PARTY scope is); the checker is the control. Admin UI
  screens for propose/confirm are slice S6. The ledger lane and the topic lane are independent, so
  for a short window one copy can hold a newer revision than the other (ADR-0397 D2 reconciliation).
  Whether this service should join `money_path_services` (2 approvals, ADR-0030) now that it
  projects money-path effects is an owner decision, not taken here.

- **Restricted receipts in aggregate counts:** ISDS run history (`/legal-inbox/isds-runs`) and the KPI
  metrics count all deliveries, before and regardless of triage. Comparing them with the visible
  list can suggest that some receipt is hidden, not which one or why.
- **Revocation is not checked** (no CRL/OCSP): the recorded reason is
  `VERIFIED_NO_REVOCATION_CHECK`, stated as such.
- Signer key-usage / ISDS-specific certificate policy OIDs are not enforced beyond chaining.
- Whether automated download by this service constitutes acceptance ("login") under §17 — and so
  starts legal delivery — is an open **legal** question; see the PR / service CLAUDE.md.
- Fiction-date weekend/holiday shifting is not modelled; the unshifted date and inputs are stored.
- OPA runs advisory (`AUTHZ_ENFORCE=false`) until the policy's shadow window; gitops manifests
  (deployment, CNPG database, OPA bundle, secrets) are not yet written.
- Reply disclosure allow-list per legal basis is an engineering default, unverified by counsel.
- PDF/A is checked by shape (header + `pdfaid` XMP entry), not full conformance (veraPDF).
- The `legal:restricted` clearance has no realm role yet, so restricted replies are fail-closed
  (nobody can draft or read them) until the legal-orders operating model (PR #17943) S-slices provision it.
- **`disclosedFields` is the maker's declaration.** Nothing parses the PDF attachments to check
  that they contain only the declared categories; the approver is the control that reads them
  (four eyes), and the digest proves they approved exactly those bytes.
- **Maker ≠ checker is per staff account, not per human.** The username and the token `sub` are both
  compared (2026-12-31 section), so renaming an account changes nothing. One human holding two
  accounts still counts as two people; preventing that is an identity-governance control in the realm
  (one human, one staff identity), not something this service can see.
- Reconciliation relies on ISDS listing the sent message within the retry delay (10 min).

## 2026-12-18 — Elevation verification for account and balance, approver inbox (ADR-0406 slice 2)

| Threat | Control | Evidence |
| --- | --- | --- |
| Any machine reads who is elevated, or records a use under someone's elevation | `/api/v1/internal/admin-elevations/*` is identity-pinned to service-account-openbank-account and service-account-openbank-balance in code (`ServiceAccountIdentity.isPrincipal`) and OPA (`machine_named`, client id bound). Humans, the elevated admin included, are refused. The live read returns no reason or ticket. | `AdminElevationVerificationHttpTest`, `legal_process_rest_ext_test.rego` |
| A use is recorded against a spoofed or foreign elevation id | `recordRemoteUse` admits only the id's own subject, live, under the row lock that serialises end and expiry; the chained path is prefixed with the calling service. | `AdminElevationVerificationHttpTest` |
| The requester approves or rejects their own elevation | Approve and the new reject compare the decider's `sub` to the requester and refuse (409); the table CHECK still forbids `approved_by = subject`. The inbox marks own rows `requestedByCaller` so the UI withholds the controls. | `AdminElevationApprovalHttpTest`, admin-ui `admin-legal-elevation.test.tsx` |
| An old, forgotten request is approved long after its reason passed | A pending request expires after 60 minutes: absent from the inbox, and refused (409) and closed as `system:expiry` under the row lock on approve or reject. | `AdminElevationStoreTest` |
| The approver is misled about who is asking, through a re-issued username | The inbox shows the username captured from the verified token together with the `sub`. The username is display only and is never compared. It is staff personal data, visible to ADMIN only, kept with the elevation record. | `AdminElevationApprovalHttpTest` |
| A rejection is read as a withdrawal in the audit log | It is logged as `REJECTED` with the rejecting admin; the event name is hashed. | `AdminElevationApprovalHttpTest` |
| Elevated use in account or balance raises no alert | The `uses` route increments the same counter as the local filter, so `LegalAdminElevationInUse` covers all three services. | `AdminElevationVerificationHttpTest` |
| Flag off here, elevation honoured elsewhere | Both machine routes answer 404 with the flag off, so account and balance cannot elevate either. | `AdminElevationDisabledHttpTest` |

The sandbox grants ordinary requests without a second approver, so they never reach the inbox there; tests prove that path.
Restricted requests always wait in it for a second administrator, in the sandbox too, and expire after 60 minutes.

## 2026-12-31 — Two-person decisions compare the token subject (#18908)

| Threat | Control | Evidence |
| --- | --- | --- |
| **S/E** A username change makes one person two, or hands a former username's rights to its next holder | Reply maker and approver, triager and maker, restriction proposer and confirmer are compared by the verified token `sub` as well as by username; either match is the same person. Withdrawing one's own draft grants, so there the `sub` decides. | `ReplyRulesTest`, `ReplyWorkflowTest`, `LegalRestrictionEffectIT` |
| **E** A token or a stored step without a `sub` slips past the comparison | Refused, never compared by username alone. A caller without a `sub` cannot triage, draft, approve, propose or confirm. A step stored without a `sub` before V19 cannot be approved or confirmed: withdraw and redraft the reply, triage the receipt again, propose the next restriction revision. Who triaged or proposed first stays excluded by username. | `LegalReplyHttpTest`, `ReplyWorkflowTest`, `LegalRestrictionEffectIT` |
| **T** A `sub` is changed after the fact, or the application check is bypassed | V19 CHECKs refuse equal subjects on both sides; the row guards freeze the maker's and proposer's `sub`. | `ReplyWorkflowTest`, `LegalRestrictionEffectIT` |
| **I** A new identifier of staff is disclosed | The columns V19 adds are in no API response, event or log. The reply response is pinned by test; the other views list their fields explicitly. | `LegalReplyHttpTest` |

**Accepted:** the newest triage is the one a reply relies on, so that one must name its person by `sub`. An older
triage with neither a stored `sub` nor a `triager_sub` (V12) still excludes its person, but by username
only: the append-only record cannot be completed, and refusing the receipt for ever would stop a statutory
reply. Withdrawing a draft without a `sub` is decided by username too; it releases nothing. Admin elevation
(ADR-0406) is unchanged: it compares the `sub` only, and the username there is display only.

**Residual:** A person excluded by username only, because their restriction proposal was recorded without a `sub`,
is not recognised after a rename and could confirm a colleague's replacement of it.

**Withdrawn drafts:** a new reply has its own id and maker and the system copies nothing into it, with or
without a `sub` on the withdrawn draft. A colleague may submit the same content again and then answers for it
as its maker, so the maker of the withdrawn draft may review the new reply.

V19 is additive. During the rollout an older replica leaves the new columns empty, and the newer one refuses
to complete a decision on such a row. Until every replica runs this version, and after a rollback, the earlier
version still compares usernames only. Refusals keep their codes; no new endpoint, role or network edge.
