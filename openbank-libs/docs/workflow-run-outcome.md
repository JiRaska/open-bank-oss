# Workflow run outcome — `WorkflowLivenessRecorder.recordRun`

`DomainMetrics.registerWorkflowLiveness` returns a recorder whose `recordSuccess()` marks a
scheduled workflow as alive (ADR-0237). A job that loops over units of work (accounts, pairs,
files) and survives a per-unit failure must not call it unconditionally. A run where every unit
failed or was skipped then reads as healthy. Interest accrual did exactly that in sandbox: 0 of
106 accounts accrued, every balance read refused, liveness still recorded.

Use `recordRun(succeeded, failedByReason)` for a batch with known unit counts. It records
`openbank_workflow_outcome_total{workflow,outcome}` once per run:

| outcome | observed result | refreshes liveness |
|---|---|---|
| `succeeded` | At least one successful unit and no failures | Yes |
| `nothing_to_do` | Zero successful units and zero failures | Yes |
| `degraded` | Some units succeeded and some failed | No |
| `failed` | No units succeeded and at least one failed | No |

Use `recordRun(WorkflowOutcome.Failed)` for a run-level failure when unit counts are unavailable.
The legacy policy parameter is retained for compatibility. Both policies classify partial runs
as degraded. The production gate enforces a shrinking baseline for deprecated direct
`recordSuccess()` calls.

Every unit is also counted in `openbank_workflow_units_total{workflow, outcome, reason}`, with
`outcome` set to `succeeded` or `failed`. `reason` is `none` for successes. For failures it is the
caller's code and must match `^[a-z_]{1,40}$`. It is a metric label, so it has to be a short,
closed code such as `balance_unavailable`, never an id or a message. Any other value is rejected
with `IllegalArgumentException`.
