# MCP proposal fraud evidence

ADR-0384 D5 adds shadow-only fraud evidence to MCP-originated payment proposals. Approval calls fraud-service before taking the proposal row lock and outside the approval transaction. The call has a bounded timeout. In `SHADOW` mode every fraud-side failure—including timeout, error and an unreadable verdict—is recorded as unavailable evidence and the customer-approved flow continues. Caller cancellation still propagates. `ENFORCE` is refused at startup because blocking semantics are not implemented.

The approved transition persists the returned verdict, bounded reasons and model version, or `VERDICT_UNAVAILABLE` with a bounded cause. The same optional evidence is carried additively on `PaymentProposalApproved`; existing consumers remain compatible. No shadow result is a customer-facing decision and no auto-pause or SCA-resume behavior belongs to this slice.

`DelegationFraudProposalScoringPactConsumerTest` records both the successful scoring interaction and malformed-origin `400` against the literal `/api/v1/fraud/score` route. The committed pact is replayed by fraud-service's `@PactFolder` provider tests, so a route or response-schema drift fails before merge.

The cross-namespace fraud URL is declared in the delegation Deployment environment. Generated NetworkPolicies are verified with `python3 openbank-infra/scripts/gen-network-policies.py`; the resulting fraud-service ingress rule admits delegation only on the declared service port.
