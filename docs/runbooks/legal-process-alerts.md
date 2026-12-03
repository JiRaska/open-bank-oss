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
`dmSenderIdent` (`OB-<replyId>`) before any resend. A `FAILED` row is re-armed by setting
`state = 'PENDING'` and `next_attempt_at = now()`; the reconciliation still runs first.

## LegalReplyDuplicateSend

Reconciliation found a second ISDS message for a reply that already had a dmID. The authority
holds two copies of the same disclosure. Both are evidence (`legal_reply_send_attempt`, WORM
objects under `replies/<replyId>/`). Escalate to legal counsel — whether and how to notify the
authority is a legal decision — and open an incident to find how the lease or reconciliation was
bypassed.
