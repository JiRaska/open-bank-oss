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

## Staged capacity packet for domestic-payment (#16630 PR-1)

`native-pilot-capacity.domestic-payment.json` is a REAL capacity-stage packet staged with
`review.status: "pending"`. Running the preflight against it answers **NO-GO until the capacity/config
owner completes the review** — that refusal is the gate working, and the completed packet becomes the
approval artifact. The concrete numbers it stages:

- **Per-pod pool caps: reactive 4 + JDBC 2**, explicit in gitops on the domestic-payment Rollout
  (`QUARKUS_DATASOURCE_REACTIVE_MAX_SIZE` / `QUARKUS_DATASOURCE_JDBC_MAX_SIZE` in
  `openbank-infra/gitops/components/payments/payments-services.yaml`), overriding the previous
  reactive 20 from `application.yaml` and the implicit Quarkus JDBC default of 50. These values are
  the owner-review subject: the reactive 20→4 reduction is a money-path behavior change, accepted
  only by the two human approvals, never by the merge of the caps PR itself.
- **DB budget: 80** = `domestic-payment-db` max_connections 100 (CNPG default, no override in
  `payments/postgres.yaml`; confirm via `cnpg_pg_settings_setting{name="max_connections"}`) minus a
  non-pilot reserve of 20 (also review-pending).
- **Pilot plan: 10 replicas, surge 1** → (10 + 1) × (4 + 2) = **66 ≤ 80**, headroom 14. Ten replicas
  is the floor for the reviewed 10%/30% checkpoints to map cleanly to whole endpoints; replicas stays
  1 in git until the handoff window.
- **Node-capacity ask (separate owner evidence, not covered by the connection formula):** 10 pods ×
  (250m CPU + 25m OPA sidecar request, 512Mi + 32Mi) ≈ **2.75 CPU / 5.4 Gi requests** at the pilot
  replica floor, plus surge headroom for one more pod during rollout.

## Sequencing map (#16630)

1. **PR-1 (this artifact):** explicit pool caps in gitops + staged pending capacity packet. No
   routing, no replicas, no analysis change; pods roll once under the existing legacy analysis.
2. **PR-2:** replica scale-up to the pilot floor + the handoff manifests (selector-ignore exclusion
   scoped to the two domestic Services in `apps/payments.yaml`). Owner completes the capacity review
   before this lands.
3. **Operator handoff** (cluster, not repo): the seven steps of `HANDOFF_ORDER` in order, Rollout
   paused, PodTemplate frozen throughout, evidence ref per step; then a handoff-stage packet is
   validated.
4. **PR-3:** strict-template flip on domestic-payment (`openbank-money-path-canary-strict`,
   `podTemplateHashValue: Latest`) as a reviewed baseline migration of the preservation guard —
   never before traffic and abort/recovery proof exist.
5. **Arm:** only after a strict-activation-stage packet passes preflight on fresh evidence.

## OWNER ADJUDICATION REQUESTED — traffic source for the strict window

The strict-activation stage needs ≥5 measured canary requests in a 2-minute lookback plus 5
consecutive non-empty samples. At observed domestic volume this may never arrive from organic
traffic. The handoff rule says "do not manufacture traffic to make the gate pass"; the adjudication
is where that line falls:

- **Candidate (permitted?):** ADR-0252 real-path tainted journeys — the staged
  `journey-synthetic-own-account-transfer` (currently `suspend: true`) exercising the REAL routing
  path (public edge → customer-edge → domestic-payment) under `x-openbank-synthetic: true`. These are
  bank-owned production workload exercising the actual controls, which is ADR-0252's thesis, and they
  land proportionally on the canary under the native replica-weighted model. Pending the
  `domestic-payment` journey's phase-1 blockers (`journeys.yaml`: provisioned trusted synthetic
  payment principal + one verified end-to-end run proving FINREP/COREP and AML-baseline exclusion).
- **Stays prohibited:** direct-to-canary manufactured traffic (hits on the `*-canary` Service or a
  dedicated load generator) — it proves the pod answers, not that real callers reach the canary, which
  is the actual #16630 defect.

**Requested ruling:** do ADR-0252 real-path tainted journeys count as the finite-sample traffic
source for the strict window, or must the pilot wait for organic real traffic only? Record the answer
and the reviewer/evidence fields in `native-pilot-capacity.domestic-payment.json` (and later stage
packets) before PR-2 merges.
