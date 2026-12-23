# Arrears exclusion is per loan

`loan.stage_changed` describes one loan. Engagement stores the latest observation of each loan in `loan_arrears_observation` and keeps the party `ARREARS` exclusion while any of that party's loans is overdue. Curing one loan does not clear the exclusion if another loan is still overdue.

An event is applied only when its observation time is strictly newer than the row already stored for that loan. The observation time is `occurredAt`, or `asOf` when `occurredAt` is absent. A late or repeated delivery therefore cannot reopen a loan that a newer event already cured, and cannot clear a loan that a newer event already marked overdue.

## Backfill

Old `loan.stage_changed` messages are not replayed. On 2026-12-22 the sandbox lending outbox held 15 dispatched stage-changed payloads from 2026-12-16. None of those payloads contained an in-body `eventType`, so the consumer acknowledged them without writing `ARREARS`. The same day, lending's latest provisioning snapshot had 15 loans with `days_past_due > 0`, and `party_adverse_state` held no `ARREARS` row.

Those customers are already in arrears and will stay outside the exclusion until each loan emits a later stage change, or until an operator seeds `loan_arrears_observation` from lending's current provisioning snapshot and then sets `ARREARS` for every party that has an overdue observation. This migration does not embed live loan or party ids, and it does not replay the acknowledged messages.
