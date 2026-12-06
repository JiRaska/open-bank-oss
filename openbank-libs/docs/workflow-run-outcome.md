# Workflow run outcome — `WorkflowLivenessRecorder.recordRun`

`DomainMetrics.registerWorkflowLiveness` returns a recorder whose `recordSuccess()` marks a
scheduled workflow as alive (ADR-0237). A job that loops over units of work (accounts, pairs,
files) and survives a per-unit failure must not call it unconditionally. A run where every unit
failed or was skipped then reads as healthy. Interest accrual did exactly that in sandbox: 0 of
106 accounts accrued, every balance read refused, liveness still recorded.

`recordRun(succeeded, failedByReason, policy)` decides liveness from what the run did:

| policy | records success when |
|---|---|
| `ALL_UNITS` (default) | no unit failed. Use it for money-path jobs, where a skipped unit is money not posted. |
| `ANY_UNIT` | no unit failed, or at least one unit succeeded. Use it for jobs that retry a failed unit on the next run. |

A run with nothing due (0 succeeded, 0 failed) is a success under both policies.

Every unit is also counted in `openbank_workflow_units_total{workflow, outcome, reason}`, with
`outcome` set to `succeeded` or `failed`. `reason` is `none` for successes. For failures it is the
caller's code and must match `^[a-z_]{1,40}$`. It is a metric label, so it has to be a short,
closed code such as `balance_unavailable`, never an id or a message. Any other value is rejected
with `IllegalArgumentException`.
