# Workflow run outcome — `WorkflowLivenessRecorder.recordRun`

`DomainMetrics.registerWorkflowLiveness` returns a recorder whose deprecated `recordSuccess()`
marks a scheduled workflow as alive (ADR-0237). A job that loops over units of work (accounts,
pairs, files) and survives a per-unit failure must not call it unconditionally: a run where every
unit failed would otherwise read as healthy.

`recordRun(succeeded, failedByReason)` classifies one run from its completed units:

| completed units | outcome | refreshes liveness |
|---|---|---|
| one or more successes, no failures | `succeeded` | yes |
| no successes and no failures | `nothing_to_do` | yes |
| successes and failures | `degraded` | no |
| failures only | `failed` | no |

`recordRun(WorkflowOutcome)` records an explicit outcome using the same rules. A successful outcome
must contain at least one processed unit; use `NothingToDo` for a clean empty run. `Degraded` and
`Failed` never advance the last-success timestamp. `RunPolicy.ANY_UNIT` is deprecated and ignored:
partial success is always `degraded`, so a failed unit cannot be hidden by a successful one.

Every run increments `openbank_workflow_outcome_total{workflow,outcome}` once. Every unit is also
counted in `openbank_workflow_units_total{workflow,outcome,reason}`, with `outcome` set to
`succeeded` or `failed`. `reason` is `none` for successes. For failures it is the caller's code and
must match `^[a-z_]{1,40}$`. It is a metric label, so it has to be a short, closed code such as
`balance_unavailable`, never an id or a message. Any other value is rejected with
`IllegalArgumentException`.

`openbank_workflow_success_recorded{workflow}` remains `0` until the first `succeeded` or
`nothing_to_do` run and becomes `1` afterwards. A skipped run, lock miss, degraded run, failed run,
or propagated cancellation/fatal error must not be reported as a successful empty run.
