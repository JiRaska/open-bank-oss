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
KafkaUser with Read on `openbank.accounts.account.created` and Write only on its own DLQ) turns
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

## 3. Known gaps (follow-ups)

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
- **Maker ≠ checker is per principal, not per human.** One person holding two identities (e.g. a
  personal and a second staff account) defeats it; preventing that is an identity-governance
  control in the realm (one human, one staff identity), not something this service can see.
- Reconciliation relies on ISDS listing the sent message within the retry delay (10 min).
