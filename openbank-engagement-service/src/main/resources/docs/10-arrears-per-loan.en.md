# Arrears exclusion is per loan

`loan.stage_changed` describes one loan. Engagement stores the latest observation of each loan in `loan_arrears_observation`. The party `ARREARS` exclusion clears only when no stored loan is overdue and lending's `GET /api/v1/lending/parties/{partyId}/arrears` reports that no open loan is past due. An unobserved overdue loan is invisible in the observation table, so that table alone does not clear the exclusion. If the lending read fails, the exclusion stays and the event is retried.

An event is applied only when its observation time is strictly newer than the row already stored for that loan. The observation time is `occurredAt`, or `asOf` when `occurredAt` is absent. A late or repeated delivery therefore cannot reopen a loan that a newer event already cured, and cannot clear a loan that a newer event already marked overdue.

## Backfill

Old `loan.stage_changed` messages are not replayed. On 2026-12-22 the sandbox lending outbox held 15 dispatched stage-changed payloads from 2026-12-16. None of those payloads contained an in-body `eventType`, so the consumer acknowledged them without writing `ARREARS`. The same day, lending's latest provisioning snapshot had 15 loans with `days_past_due > 0`, and `party_adverse_state` held no `ARREARS` row.

Those customers stay outside the exclusion until a later stage change is consumed. That event now asks lending whether any open loan is still past due, so curing one observed loan cannot lift the exclusion while another loan remains overdue. This migration does not embed live loan or party ids, and it does not replay the acknowledged messages.
