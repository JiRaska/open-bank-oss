# openbank-legal-process-service — agent notes

Intake of legal-process documents from the bank's Czech data box (ISDS), an operator review
queue, and four-eyes replies to the requesting authority over ISDS CreateMessage. Port **8191**. Blocking JDBC (Agroal) + Flyway; no reactive Panache. It never freezes and never
posts; the only effect it projects is a **four-eyes confirmed restriction** (ADR-0397 D2/D5).

## Invariants (do not weaken)

- **Never parse unverified content.** `IsdsSignatureVerifier` returns `content` only when the CMS
  signature verifies and chains to the configured anchors (`legal.isds.trust-anchors-path`).
  Extraction of an unverified original is `MANUAL_REVIEW` with no metadata. No anchors ⇒ all
  UNVERIFIED.
- **Legal delivery state comes only from VERIFIED delivery-info versions.** Unverified versions are
  stored as evidence and never move `legal_isds_delivery_tracking`.
- **No JDBC connection across an ISDS HTTP call.** Mutual exclusion is the `legal_isds_poll_lease`
  row, not a session advisory lock. `IsdsMailboxPollTest` asserts 0 open connections during a call.
- **Discovery must always progress.** Offset pagination; if the page budget is exceeded the
  window is halved and the run's window narrowed. Never reintroduce a "saturated → throw forever".
- **Every read is audited** in the same transaction as the read.
- Logs: mailbox key, run id, failure kind only.

## Restriction-effect invariants (do not weaken)

- **Nothing leaves before a second human confirms the digest.** Maker ≠ checker and no
  `service-account-*` confirmer in the domain AND as table CHECKs; terms frozen by trigger.
- **The outbox row is written in the confirming transaction**, relayed without a JDBC connection
  across the call. Do not "fix" a stuck projection by editing outbox rows: both receivers are
  idempotent per `(restrictionId, revision)`; propose and confirm a new revision instead.
- **The wire snapshot is built from `Restriction`, never from the case** — no reason code, case,
  authority or party data. Ledger calls use ONLY the named oidc-client `ledger-restriction`
  (`openbank-legal-process`); absent credential ⇒ the ledger lane is not attempted.

## Reply invariants (do not weaken)

- **Never send blind after an unknown outcome.** If any `STARTED` attempt exists for a reply, the
  worker searches ISDS sent messages for `dmSenderIdent = OB-<replyId>` before sending again.
  Do not "fix" a stuck reply by inserting outbox rows or clearing attempts.
- **`SEND_FAILED` only after a final reconciliation (#18747).** `ReplySendWorker.settleParked`
  moves APPROVED -> SEND_FAILED only when the outbox row is FAILED and ISDS holds no copy; the
  trigger also refuses it unless the outbox row is FAILED, and refuses SEND_FAILED -> APPROVED
  unless the row is PENDING again (the supervisor requeue resets it in the same transaction).
- **The approver approves a digest.** `content_sha256` covers recipient, basis, fields, envelope
  text and every attachment digest; draft content is immutable (trigger `legal_reply_guard`).
- **Maker ≠ checker and no machine approver** in `ReplyRules.approver` AND as table CHECKs.
- **Recipient comes from the VERIFIED inbound envelope (`dbIDSender`)**, or a supervisor override
  with a reason. Never a free-typed box id from an officer.
- **Restricted is monotonic and invisible**: criminal/FIU bases force it, the trigger refuses
  lowering it, and every read without `legal:restricted` behaves as if the row did not exist.
  Metrics carry counts only — no basis or authority tag.
- **Evidence is write-once**: `EvidenceObjectStore.put` is idempotent for identical bytes and
  throws on different bytes under the same key. PRODUCTION sending requires
  `legal.worm.backend=S3_OBJECT_LOCK` (validated at startup, bucket Object Lock checked).
- Schedulers are plain blocking methods (JDBC, no reactive Panache); see the comment on
  `ReplyScheduler` before turning them into `suspend fun`.

Reply config: `legal.reply.send.enabled` (default false), `legal.reply.default-due-days` (15),
`legal.reply.retention-years` (10), `legal.reply.jurisdiction-pack-path` (optional),
`legal.worm.backend` (`POSTGRES` | `S3_OBJECT_LOCK`), `legal.worm.s3.bucket` / `.region` /
`.prefix`. Sending uses the same `legal.isds.*` mailbox and authentication as the intake.

## Court notifications (o.s.ř. §304c(1), #18099)

`CourtNotificationConsumer` reads `openbank.accounts.account.created` (channel
`court-notification-events-in`, DLQ `openbank.dlq.legal-process.court-notification-events-in`) and
records one obligation per court for the account-service protected-account established and
duplicate-detected events.

- **Courts = verified, attested court notices for the debtor** younger than
  `notice-max-age-days`, one obligation per distinct verified sender box (newest notice pins it).
  Nothing else is ever a recipient. None found ⇒ a durable `UNMATCHED` obligation (receipt NULL)
  that the sweep re-matches once a notice is attested; never drop it.
- **The notice IS a reply** (`StatutoryDraft`): same four-eyes, outbox, exactly-once send and WORM
  evidence; due source `STATUTORY`, no recipient override. One live notice per obligation.
- **Discharged only by delivery** (ACCEPTED/FICTION), never by "sent". UNDELIVERABLE, or pending
  past `redraft-after-days`, may be redrafted. Sweep escalates once.
- Idempotent on `ce-id` and on (request, kind, other account); synthetic records create no obligation.

**Open legal questions:** is "every court enforcing against the debtor" fully covered by attested
ISDS notices; the establishment notice's deadline (`legal.court-notification.established-days`,
default 7 calendar days, not fixed by the statute text we model); whether a court notice still
means active proceedings (no termination signal is modelled, only an age limit, default 1095
days); the redraft timeout (30 days); whether the notices must be
restricted (today they inherit the receipt's triage); calendar vs working days.

## Configuration

`legal.isds.environment` = `PUBLIC_TEST` (default) | `PRODUCTION`. PRODUCTION requires
`legal.isds.production.enabled=true`, `legal.isds.auth.mode=CERTIFICATE`
(`legal.isds.auth.keystore-path`/`-password`) and a mailbox key not starting `test-`;
PUBLIC_TEST requires the `test-` prefix. All validated at startup. Secrets via env only.

## Delivery basis

`DeliveryAssessor`: ISDS status 5 ⇒ FICTION (delivery day in Prague + 10 days, §17(4) Act 300/2008),
6/7 with acceptance ⇒ ACCEPTED, 8 ⇒ UNDELIVERABLE, else PENDING (re-fetched every 6 h; expires
after 90 days when ISDS deletes the message). Weekend/holiday shifting is NOT modelled.

**Open legal questions:** the disclosure-field allow-list per legal basis (`LegalBasis`) is an
engineering default awaiting counsel; whether this service's automated download counts as login/acceptance
(starting legal delivery). Do not decide it in code.
