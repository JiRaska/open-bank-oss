<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Legal-process (ISDS intake) alerts

Rules: `openbank-infra/gitops/components/observability/prometheus-rules-legal-process.yaml`.
Service: `openbank-legal-process-service`. Run history: `GET /api/v1/legal-inbox/isds-runs`
(audited) or the `legal_isds_poll_run` table (`status`, `failure_kind`).

ISDS deletes messages 90 days after delivery and a document delivered to the box is deemed
delivered after 10 days (Act 300/2008 Sb. §17(4)) whether or not it was imported, so every alert
here is time-critical.

## LegalIsdsAuthFailing

ISDS answered 401/403. Check, in order: the client certificate's expiry (certificate mode), the
mailbox credential (basic mode, PUBLIC_TEST only), and whether the mailbox's access was revoked.
Fix the secret in the secret store; the next 5-minute run picks it up after a pod restart.

## LegalIsdsIntakeStale

No `COMPLETE` poll run for an hour. Read the latest runs' `failure_kind`:
`TRANSPORT` (ISDS or network outage), `PROTOCOL` (unexpected ISDS response — capture nothing from
the body into tickets), `STORAGE` (database), `SATURATED` (window could not be narrowed enough —
should not happen; escalate), `LEASE_LOST` (another pod took over). `INCOMPLETE` runs mean
discovery works but imports fail — see the next alert.

## LegalIsdsPendingBacklogAged

A discovered message has not been imported for an hour. Each failing import is retried every
5 minutes. Look at `legal_isds_pending.attempted_at` and the failure counters by kind. The daily
reconciliation run (`run_kind = 'RECONCILE'`) re-lists the last 90 days and re-enqueues anything
missing, so a gap closes by itself once the cause is fixed.

## LegalReplyOverdue

An open reply (draft or approved, not yet sent) is past its due date. The due date comes from the
authority's request when the officer entered one, otherwise the CZ jurisdiction pack, otherwise
`legal.reply.default-due-days`. Open the queue (`GET /api/v1/legal-replies`, ordered by due date):
drafts need an approver who is not their maker; approved replies are waiting on the sender (see
the next alert). Counts only — the alert never names a reply, an authority or a basis, because a
criminal or FIU request must not become visible outside restricted staff.

## LegalReplySendStuck

An approved reply has not been sent for an hour, or was parked `FAILED` after its retries. Read
`legal_reply_outbox.last_failure_kind` and `legal_reply_send_attempt` for that reply:
`AUTH` (certificate or credential), `TRANSPORT` (ISDS or network), `PROTOCOL` (ISDS refused the
message — check the recipient box and attachments). **Never resend by hand, never insert a new
outbox row and never clear `legal_reply_send_attempt`:** an earlier attempt may already have
reached ISDS, and the worker resolves that by searching sent messages for the reply's
`dmSenderIdent` (`OB-<replyId>`) before any resend. A parked `FAILED` row is settled by the
sender within 15 minutes: recovered from ISDS as `SENT`, or moved to `SEND_FAILED` (next alert).
Do not re-arm the outbox row by SQL; use the requeue endpoint below.

## LegalReplySendFailed

At least one reply is `SEND_FAILED`: the sender used up its retries, and a final ISDS search by
`dmSenderIdent` found no accepted copy. The reply will not leave unless someone acts, and its
statutory due date keeps running (it still counts in `LegalReplyOverdue`). Read
`legal_reply_outbox.last_failure_kind` to see why it failed, fix the cause, then either:

- **Requeue** it: a legal supervisor (not a machine) calls
  `POST /api/v1/legal-replies/{replyId}/requeue` with `expectedVersion` and a `reason`. The
  reason is stored in `legal_reply_requeue`. The reply goes back to `APPROVED` with a new attempt
  budget, and the sender reconciles with ISDS again before any resend; or
- **Replace a court notice**: draft a new notice from the obligation. It goes through four-eyes
  approval. The previous `SEND_FAILED` reply stays as evidence and can no longer be requeued.

Find actionable replies with `GET /api/v1/legal-replies`. The alert gives only a count.

## LegalReplyDuplicateSend

Reconciliation found a second ISDS message for a reply that already had a dmID. The authority
holds two copies of the same disclosure. Both are evidence (`legal_reply_send_attempt`, WORM
objects under `replies/<replyId>/`). Escalate to legal counsel — whether and how to notify the
authority is a legal decision — and open an incident to find how the lease or reconciliation was
bypassed.

## LegalReplyEvidenceUnverified

The signed copy of a sent reply, downloaded from ISDS, failed signature verification or named a
different dmID at least three times in three hours. Each such copy is kept under
`replies/<replyId>/sent-unverified-*.zfo` and is never recorded as the reply's copy. Check the
ISDS trust anchors and signer pins first (a rotated ISDS signing certificate fails every copy),
then whether ISDS returned a different message. The reply itself was sent; this is missing
evidence, not a missing disclosure.

## LegalReplySignedCopyMissing

A sent reply has had no verified signed copy for six hours. Follow-up runs every 15 minutes and
retries; see the alert above for verification failures, or the failure counters for `AUTH` /
`TRANSPORT`. ISDS deletes messages 90 days after delivery: the copy must be secured before then.

## LegalRestrictionEffectPending

A four-eyes confirmed legal restriction revision has not reached its target (`ledger` = the
posting fence PUT, `topic` = `openbank.restriction.snapshots`) for over 15 minutes. The case is
decided but the effect is not projected.

1. `ledger`: check `LegalRestrictionIdentityMissing` first, then ledger-service health and its
   OPA decision log for `ledger.restriction.apply` (only `service-account-openbank-legal-process`
   is admitted).
2. `topic`: check the legal-process KafkaUser and the keystore ExternalSecret.
3. The relay retries with backoff on its own. Never insert, edit or delete outbox rows by hand:
   both receivers are idempotent per `(restrictionId, revision)`.

## LegalRestrictionProjectionRefused

The receiver answered a terminal refusal (`last_failure` such as `HTTP_409`) for a revision.
A 409 means the ledger already holds a different snapshot at the same revision: investigate,
then propose and confirm a NEW revision under four eyes. Do not reset the failed row.

## LegalRestrictionIdentityMissing

The KV entry `keycloak/legal-process-service` (`client_secret` of Keycloak client
`openbank-legal-process`) is not seeded. Seed it (runbook 0009, "Per-service M2M client"); the
pod picks it up after the ExternalSecret refresh and a restart.

## ADR-0397 D8 KPIs

Measured from the service's own database at startup and every 5 minutes (`LegalKpiScheduler`,
`ReplySla`); never seeded, 0 for an empty queue. Labels are closed enums only: restricted
receipts, cases and replies are counted inside the same aggregates and never separately
(tipping-off).

| Metric | Meaning |
|---|---|
| `openbank_legal_backlog_items{stage}` / `openbank_legal_backlog_oldest_age_seconds{stage}` | work queue by stage: `unclassified` (from receipt), `reply_draft` (from draft), `reply_approved` (from approval) |
| `openbank_legal_reply_deadline_at_risk` | open replies due today or within two days |
| `openbank_legal_reply_overdue` | open replies past their due date (the breach; `LegalReplyOverdue`) |
| `openbank_legal_extraction_receipts{outcome}` → `openbank:legal_extraction_straight_through:ratio` | share of extractions needing no manual review |
| `openbank_legal_instruments` / `..._corrected` → `openbank:legal_instrument_corrected:ratio` | share of instruments whose reviewed data was revised |

Not measured yet: served→applied latency and restrictions left unreleased after case discharge.
Both need restriction emission from this service (ADR-0397 D9 S4) and a discharge state, which
do not exist yet; a metric for them now would report a constant 0 that reads as "healthy".

## LegalReplyDeadlineAtRisk

An open reply (draft or approved) is due today or within two days. Open the reply queue
(`GET /api/v1/legal-replies`, ordered by due date), get the draft approved by a second person,
and confirm the send outbox is draining. If nothing is done it becomes `LegalReplyOverdue`.

## LegalIntakeUnclassifiedAged

A received legal document has had no classification and no reply for over two days. Statutory
periods run from delivery, not from when someone looked: open the legal inbox, classify the
receipt (or start the reply) and assign it.

## LegalKpiMetricsAbsent

The service is running (its reply counters are scraped) but at least one KPI gauge is missing,
so `LegalReplyDeadlineAtRisk`, `LegalIntakeUnclassifiedAged` and the KPI ratios cannot change.
Both sources are `@Startup` beans that measure at boot and a failing boot measurement stops the
pod, so a Ready pod without them almost always means the meter registry is not wired, or a
metric was renamed without updating the rule. A measurement that fails LATER does not remove
the gauges, it freezes them; that case is `WorkflowLivenessStale{workflow="legal-kpi-measure"}`.
Check the pod log for `LegalKpiScheduler` / `ReplySla` errors and `/q/metrics` for
`openbank_legal_`.

## LegalCourtNotificationOverdue

A §304c(1) court-notification obligation (protected account established, or a second protected
account discovered) is past its date without a delivered notice. Open
`GET /api/v1/legal-court-notifications` (ordered by due date). An `OPEN` obligation needs an officer
to draft the notice (`POST /api/v1/legal-court-notifications/{id}/notice`, PDF/A attachment); a
`DRAFTED` one needs an approver who is not its maker (`/api/v1/legal-replies/{replyId}/approval`);
a `SENT` one waits for ISDS delivery. The recipient is always the sender of the court's verified
notice and cannot be overridden here. The sweep has already escalated each overdue obligation once
(`escalated_at`). Counts only: the alert never names a court, debtor or account.

## LegalCourtNotificationUnmatched

A §304c(1) duty has no known court: the protected-account event matched no court notice attested
for that debtor with a verified signature (within `legal.court-notification.notice-max-age-days`).
The duty is a durable `UNMATCHED` obligation, listed only in `GET /api/v1/legal-court-notifications/unmatched` (supervisor or counsel holding `legal:restricted`: it reveals that the debtor holds a protected account), and fires
until resolved. Either attest the court's ISDS notice for the debtor (the 15-minute sweep then
re-matches it into per-court obligations, same due date), or identify the enforcing courts from the
case file and notify them by hand.

## LegalCourtNotificationEventMalformed

A `ProtectedAccountEstablished` / `ProtectedAccountDuplicateDetected` record could not be read and
was dead-lettered to `openbank.dlq.legal-process.court-notification-events-in`; no obligation
exists at all. Fix the cause and replay the record (the consumer is idempotent on the event id).

## LegalAdminElevationInUse

At least one request was admitted under an ADR-0406 elevation in the last five minutes, in Legal
Process itself or in account-service or balance-service, which ask Legal Process to admit and record
each one. A later authorization check can still deny the request. This activity is expected only
during debugging or repair in the sandbox when the elevation flag is enabled.

1. Find the recent request in `legal_admin_elevation_log` by time and READ/WRITE access, then
   follow its elevation ID to `legal_admin_elevation`. The elevation may already have ended. A path
   starting `account-service:` or `balance-service:` indicates an ordinary elevation in that service.
   For an older record, establish the deployment version before interpreting that prefix. A new
   restricted use with either prefix needs investigation through the restricted legal channel.
2. Confirm the ticket matches the reason and actor. If it does not, escalate as possible misuse.
   If the elevation is still open, have the elevated administrator end it through
   `POST /api/v1/admin-elevations/current/end`.
3. Preserve the append-only, hash-chained audit log.

## LegalAdminElevationRestrictedInUse

Critical. Legal Process admitted a request under a restricted grant (ADR-0406 D7).
A different administrator must approve one case for at most 30 minutes. Admission happens before
the handler checks access to the data. A page alone does not establish that a document was read.

1. In the approved restricted channel, locate recent `REQUEST` entries with `restricted = true`
   in `legal_admin_elevation_log`. Follow the elevation ID to the request and its approval.
   Compare the hash-chained `scope_case_id` on those records with `restricted_case_id` on the grant.
   They must identify the same case even on list requests. A null scope on a pre-V18 record means
   unknown. Do not assign a case retrospectively.
2. Check `case_id` separately. It comes from the URL and can be empty on a list, a receipt or a
   reply. A different case in the URL may be a refused attempt. Establish the outcome before
   reporting disclosure. A list offset does not tell you which rows were returned.
3. Confirm that two different people requested and approved access, the ticket justifies that case,
   and each read is within its lifetime. Verify that linked evidence belongs only to that case.
   Shared evidence, unlinked receipts, court notifications and unmatched obligations must
   stay hidden. A court trigger does not prove a link to the approved case. A case grant cannot
   authorise writes or remote operations in Account or Balance.
4. Escalate a missing or conflicting scope on a new restricted use, an unexpected successful read,
   or an unjustified grant as suspected misuse through the restricted legal channel. Preserve the
   log, chain head and external anchors. Keep identifiers and content out of alerts, incident text,
   chat and ticket titles. Have the holder end an open grant using
   `POST /api/v1/admin-elevations/current/end`.

### Single-case upgrade and rollback

1. Before deployment, stop new requests and approvals through the authorised change process.
   While the old version can still end grants, end every active grant and cancel or reject pending
   requests. Verify no live or pending grant remains. Disable elevation on all participating services
   and drain old workers before the first case-bound request. Keep the production gate closed.
2. Apply V18 through the approved migration path. Keep historical scope values null and the old
   hash chain intact. A legacy restricted row without a scope must not be used or approved.
3. Keep elevation disabled until **all** service replicas, policy readers and admin consoles understand
   the binding. One older replica can still grant global access. Check that the ordinary remote
   contract still works and the restricted one is refused in an isolated test environment.
   Verify both the list and direct-read denial cases, chain integrity and the external watermark.
   Re-enabling requires a separate owner decision.
4. Before rollback, drain grants and pending requests again and disable elevation. Retain the V18
   columns and the original evidence. Never roll back to an enabled reader that ignores the scope.

## LegalAdminElevationAnchorVerificationFailed

The production verifier recomputes the local hash chain and compares its exact head with the
audit-service watermark. `integrity_failure` means a missing, different or locally broken head;
`unavailable` means the database or audit-service could not answer and is **not** evidence of
integrity. Preserve `legal_admin_elevation_log`, its chain head and the outbox. Check audit-service
health and watermark first; if integrity failed, restrict privileged database access and investigate
the first broken sequence. Never reset the local head or forge an external watermark to clear it.

## LegalAdminElevationAnchorOutboxStale

An external-anchor commitment has remained undelivered for over 15 minutes. Inspect
`legal_admin_elevation_anchor_outbox.last_error`, `attempt_count` and relay/broker logs. Restore
Kafka or audit-consumer availability and let the relay retry. Do not edit or re-enqueue rows: the
same event id and byte-identical payload are required for replay deduplication.

## LegalAdminElevationAnchorRelayFailing

A publish, acknowledgement or durable delivered-mark attempt failed. A pending row is retried; an
acknowledged publish whose database update failed can be safely redelivered because audit-service
deduplicates the exact event id and payload. Check broker connectivity and database health, then
confirm the outbox drains and the audit watermark advances.

## LegalAdminElevationAnchorWatermarkLag

The local chain is intact but audit-service's durable watermark is behind it. Check the outbox,
relay failures and the `admin-elevation-audit-in` consumer. A lag is not proof of tampering, but the
external evidence is incomplete until it reaches the exact local head. Do not advance the watermark
by hand or bypass the strict consumer.


## LegalAdminElevationAnchorMetricsAbsent

A running legal-process pod no longer exposes at least one boot-registered admin elevation evidence
series. Check `AdminElevationAnchorEvidenceMetrics` registration and the service scrape. Until the
series return, verification, outbox, relay-failure and watermark-lag alerts may be blind. An
undeployed service is intentionally not gated by this companion; total scrape loss belongs to the
fleet target alerts.
