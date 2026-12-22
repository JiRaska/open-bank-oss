# Domestic Payment native-canary preflight (#16630)

This procedure prepares a reviewed handoff for a future Domestic Payment pilot. The preflight
validates a JSON evidence packet only: it does not read a cluster, create traffic, change routing,
or approve a deployment. Do not start a pilot until the service, database, and operations owners have
reviewed the evidence and the normal release approvals are complete.

## Why the handoff is staged

The current Rollout has stable and canary Service references, while the HTTPRoute and in-cluster
clients use the stable Service name. Argo Rollouts pins the configured stable Service selector to
the stable ReplicaSet hash. A native replica-weighted canary can cover both ingress and east-west
clients only after the stable Service selects both ReplicaSets. Replica weighting is approximate:
small replica counts round to whole endpoints, so a nominal 10% canary can receive all requests
when only one endpoint exists. See the [Argo Rollouts canary documentation](https://argoproj.github.io/argo-rollouts/features/canary/)
and the [v1.10.0 service reconciliation](https://github.com/argoproj/argo-rollouts/blob/v1.10.0/rollout/service.go#L255-L299).

Keep the PodTemplate frozen and the Rollout paused across each ownership transition. The safe order
is:

1. Pause the Rollout and freeze PodTemplate changes. Confirm there is no active update.
2. Remove both `stableService` and `canaryService` references from the Domestic Rollout. Sync and
   verify that the controller no longer owns either Service selector.
3. Exclude only the Domestic stable and canary Services from the payments Argo CD Service-selector
   ignore rule. Preserve the app-wide ignore for the other payment Services; it is shared by other
   Rollouts. Sync and verify Argo CD restores the primary Service's base selector.
4. Verify the primary Service selector and endpoints include all intended healthy Domestic pods.
   Delete the now-unused canary Service only after confirming nothing references it.
5. Keep the Rollout paused until the handoff is reviewed and the replica floor is ready. Do not
   permit a new revision between steps 2 and 4: with an empty Service reference, the Rollouts
   controller stops reconciling that selector and does not clean up the old hash selector.

This is a handoff plan, not a manifest change. Do not execute it from this repository check.

## Capacity evidence

`native_pilot_preflight.py` requires explicit, owner-reviewed per-pod reactive and JDBC pool caps,
the database connection ceiling, a reserve for all non-pilot and operational connections, proposed
replica and surge bounds, and reviewed rollout exposure bounds. It calculates:

```text
maximum pods = desired replicas + maximum surge
required connections = maximum pods × (reactive cap per pod + JDBC cap per pod)
available budget = database max_connections − non-pilot reserve
```

Both connection pool caps must be explicit in service configuration; do not rely on defaults. The
service currently sets the reactive cap to 20, while the JDBC cap is not explicit. Quarkus 3.40
documents a JDBC default of 50; this is useful for detecting risk, not a substitute for reviewed
configuration. Review the [Quarkus 3.40 datasource guide](https://quarkus.io/version/3.40/guides/datasource/)
and the exact configuration resolved by the running service before supplying evidence.

For illustration, 10 replicas with a surge bound of 3, 20 reactive and 50 JDBC connections per pod
would require 910 connections. A database ceiling of 100 with a reserve of 20 provides a budget of
80, so that plan must fail. The synthetic self-test uses reviewed caps of 4 and 2, 10 replicas,
surge 1, ceiling 100, and reserve 20: it requires 66 of 80 available connections. These are test
fixtures, not approved production values.

Replica rounding is checked separately. For each `setWeight`, the packet states the maximum
acceptable canary endpoint fraction (`maximum_canary_endpoint_fraction`). The checker calculates
`ceil(replicas × weight / 100) / replicas` as a rounded ReplicaSet endpoint admission bound. This
does not predict or bound observed HTTP traffic share: endpoint readiness, persistent connections,
and load-balancer behavior can skew requests. Measure actual canary requests from telemetry before
using strict analysis. Ten replicas are the minimum for the 10% and 30% checkpoints to map cleanly
to endpoint counts. Confirm compute, memory, and node capacity with their owners as separate
evidence; the connection formula covers only maximum pool admission using the explicit per-pod caps
and reviewed non-pilot reserve, not actual active connections or system-wide capacity.

## Evidence packet and checks

Use the fields and types in `native_pilot_preflight.py` as the schema. `review`, `database`, and
each rollout step must point to reviewable evidence. For `handoff` and `strict-activation`, include
ordered handoff evidence for every step and attest that the PodTemplate remained frozen. The
`strict-activation` stage additionally requires:

- analysis template `openbank-money-path-canary-strict` with
  `podTemplateHashValue: Latest` (Argo v1.10 supports `Stable` and `Latest`; see the
  [pinned API definition](https://github.com/argoproj/argo-rollouts/blob/v1.10.0/pkg/apis/rollouts/v1alpha1/types.go#L832-L850));
- at least five measured canary requests in the strict template's 2-minute lookback and five
  consecutive successful, non-empty samples at its 30-second interval;
- fresh UTC traffic evidence tied to the exact canary hash; and
- sandbox evidence that abort/recovery was exercised and the stable Service remained healthy.

These are preflight thresholds for evidence quality. They do not generate requests or prove a
business SLO. At the observed low Domestic request volume, wait for real traffic to satisfy the
minimum; do not manufacture traffic to make the gate pass. Strict analysis remains inactive until
the separate reviewed migration updates the rollout and its preservation guard.

Run the local refusal and synthetic acceptance cases:

```sh
python3 openbank-infra/tests/canary/native_pilot_preflight.py --self-test
python3 openbank-infra/tests/canary/check.py --self-test
```

Validate an owner-reviewed packet without any cluster calls:

```sh
python3 openbank-infra/tests/canary/native_pilot_preflight.py --plan reviewed-plan.json
```

`native-pilot-capacity.example.json` is a synthetic capacity-stage packet that demonstrates the
input shape and passes the arithmetic checks; it is not operational evidence or an approval.

The checker refuses missing reviews, implicit pool caps, insufficient DB budget, excessive replica
rounding, out-of-order ownership handoff, stale traffic evidence, or missing strict-analysis and
recovery evidence. A passing result says only that the packet meets these preflight checks.
