# Four-eyes: binding an approval to the request that consumed it

`AuthorizeInterceptor` pauses a `four_eyes_required` action with a pending approval and, on the
retry that carries `X-Approval-Id`, consumes the approval (`markExecuted`) before the resource body
runs. After that, the approval's status is `EXECUTED` — and so is every approval consumed by an
earlier call. A resource that re-checks the approval itself (the sanctions agent-maker CLEAR does,
to record the human checker as reviewer) therefore cannot tell "consumed now" from "consumed last
week" by the status alone.

`FourEyesConsumption` (request-scoped, `com.openbank.libs.authz`) answers that: the interceptor sets
`consumedApprovalId` to the id it consumed for the current request, and nothing else can set it
(`internal` setter). A resource binds to the approval by requiring the header id to equal it:

```kotlin
@Inject lateinit var fourEyesConsumption: Instance<FourEyesConsumption>

val consumed = fourEyesConsumption.takeIf { it.isResolvable }?.get()?.consumedApprovalId
val approval = approvalIdHeader()?.takeIf { it == consumed }?.let { approvals.find(it) }
```

It is `null` when four-eyes did not run for the call (the policy did not flag the action) or the
call was paused, so a replayed id is refused even if a policy regression stops gating the action.
Outside an HTTP request there is no request scope; the record is skipped with a warning and a
binding resource fails closed.

## What the checker is shown

The fingerprint binds the whole request, so the stored summary must show the whole request too. It is
never cut: a summary (generic or rendered) longer than the store's `maxSummaryLength` refuses the call
with 422 and issues no approval. The limit is 8192 characters in `RedisApprovalStore` and 1024 in the
Postgres stores, whose column has that width. An action whose normal requests exceed it needs an
`ApprovalSummaryRenderer` that names what matters. Redacted credential-like fields appear as `***`.

Earlier releases cut a longer summary to exactly 1024 characters ending in `…`. An approval stored that
way can still be rejected, but it can no longer be approved (422), and one approved before the upgrade is
not consumed: the maker's retry issues a new approval with the full summary.

## Annotation faults

`AuthorizeInterceptor` cannot decide a call when `@Authorize` is declared only on the class, or when
`resource = "#name"` names no parameter of the method, or `#name.property` no readable property.
With `authz.enforce=true` it answers 503; in
advisory mode it logs and proceeds. Both count as
`openbank.authz.decisions{outcome="misconfigured"}`. A parameter or property whose value is `null` is not a fault:
the policy is asked without a resource.

## Reading the approval in a resource

Two rules for a resource that reads the approval id itself:

- **Never take `X-Approval-Id` as a method parameter.** `@Authorize` fingerprints every business
  argument; the first call (no header) and the retry (with it) then never match, and every retry
  mints a new pending approval. Read it from `HttpHeaders`.
- **Accept `EXECUTED` only.** The interceptor consumes before the body runs; an `APPROVED` approval
  in the body was not consumed by four-eyes.

Reference: `SanctionsResourceV3.review`, `AgentClearFourEyesFlowIT` (#16593).
