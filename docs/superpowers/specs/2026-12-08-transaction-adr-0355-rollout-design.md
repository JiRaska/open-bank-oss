# ADR-0355 transaction-service environment rollout design

**Date:** 2026-12-08
**Status:** reviewed target design; execution remains owner-controlled
**Tracking:** Refs #13888

## Scope and safety boundary

Prepare the reviewed sandbox GitOps source for ADR-0355. The change does not release deployment holds #13231 or #13888, approve an `approved_image`, pause the outbox, mutate Temporal routing, run a rollout, or apply anything to a cluster. The main checkout remains untouched; all work uses `chore/transaction-adr-0355-rollout` in its dedicated worktree.

The candidate and retained images are fixed to these reviewed artifacts:

- SDK 1.25.1 retained worker: `265175468565.dkr.ecr.eu-north-1.amazonaws.com/openbank-transaction-service:sandbox-9e765663@sha256:4098cd84fd6c5fd39351c9fe6b94d57bb482fcb1e6e3c7a6874cbc655b4305d1`.
- SDK 1.40.0 versioned worker and API: `265175468565.dkr.ecr.eu-north-1.amazonaws.com/openbank-transaction-service:sandbox-cb1141ed@sha256:b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae`.

These `tag@digest` values identify the reviewed artifacts. The worker Deployments use their digest-only forms (`openbank-transaction-service@sha256:4098…4305d1` and `openbank-transaction-service@sha256:b776…c5ae`), while the API Rollout retains the candidate `tag@digest` reference in the later compatible-v1 change. Workers therefore remain immutable without being classified as two different `sandbox-<sha>` rollout pins for the same image name.

## Chosen topology

1. `transaction-worker-legacy-4098cd84fd6c` is an independent unversioned SDK 1.25.1 Deployment. It preserves the old image, workflow/activity polling, runtime credentials, TLS, OPA bundle, probes and management port.
2. `transaction-worker-b776da75fb77` is an independent SDK 1.40.0 Deployment. It uses deployment name `payment-execution` and the raw 64-character image digest as its immutable build ID.
3. Both workers use the existing `openbank-payment-execution` task queue, disable schedulers and outbox dispatch/retention, and allow at least 60 seconds for termination. Their selectors cannot match either API Service.
4. The API Rollout uses the candidate digest and `OPENBANK_TRANSACTION_WORKER_ENABLED=false`. `OPENBANK_TEMPORAL_ENABLED=true` remains because API processes still start workflows. Outbox dispatch remains enabled; add an explicit `OPENBANK_OUTBOX_DISPATCH_ENABLED=true` so the API/worker role split is visible in the environment source.
5. Each worker gets only its management-ingress NetworkPolicy. The fleet PodMonitor already scrapes the preserved management port. The generated ingress generator deliberately excludes documents annotated `openbank.tech/worker-image-digest`, so it cannot add same-namespace or admin-ui authority beside the renderer's policy. No API Service, ServiceMonitor, HPA or single-replica PDB is added.

The existing renderer is the source of both worker Deployments. Its `Recreate` strategy is replaced with terminate-first `RollingUpdate` (`maxSurge: 0`, `maxUnavailable: 1`) because this Argo application uses server-side apply. The renderer documentation is corrected to identify this repository's reviewed `openbank-infra/gitops/components/payments` source as the environment target; it still has no apply or garbage-collection operation.

## Immutable publication protection

The reconcile image-pin writer currently rewrites every matching `sandbox-*` reference, including an existing digest. Without a guard it would replace a retained worker image while leaving its Deployment name and Temporal build ID unchanged.

The writer will therefore skip only YAML documents carrying `openbank.tech/worker-image-digest`. The skip is document-scoped, applies both to ordinary rewrites and concurrent-publication analysis, and leaves ordinary API image references rewriteable. Tests prove that two immutable workers survive a newer publication byte-for-byte, the API reference advances, and a mixed multi-document file does not hide the API reference from race checks.

## Owner-controlled activation

Argo sync may create both workers and update the Rollout specification, but the first canary step is an indefinite pause. No candidate API traffic is introduced before explicit promotion. Sync waves are not treated as Temporal routing controls and no automatic routing Job is introduced.

After merge and a separately authorized sync, the operator must:

1. Verify both worker Deployments are Available with the exact image IDs/digests and zero restarts; verify old unversioned workflow/activity pollers and new `payment-execution/<candidate-digest>` workflow/activity pollers on the deployed Temporal server.
2. Verify database, Kafka, OIDC/TLS and OPA connectivity, management scraping and absence of worker endpoints in both API Services.
3. Replay the immutable original histories and prove existing unversioned-history migration on the deployed server. A local server 1.31.2 test does not substitute for this environment evidence.
4. Ramp the candidate using `temporal worker deployment set-ramping-version`, inspect new execution version information, then set it Current only after pilot acceptance. Do not invent a wake-up signal; `PaymentWorkflow` has no such handler.
5. Promote the paused API Rollout through 10% and 30% only after routing acceptance. Confirm candidate API pods have their worker disabled and outbox dispatch enabled.
6. Retain both worker Deployments until server-side drainage proves no pinned executions or pending activities require a version. HTTP zero traffic and Rollout Healthy are not drainage evidence.

Rollback of new starts uses `set-ramping-version --percentage=0` during a ramp or `set-current-version --unversioned` after candidate activation, returning new starts to the retained unversioned worker. It does not move already pinned histories, delete the candidate worker or authorize an SDK-incompatible reset. Candidate workers remain until their pinned executions drain or a separately reviewed compatible recovery version is available.

## Gates and known blocker

Run renderer/writer unit tests, immutable replay suites, the real-server versioning test where Docker is available, manifest/YAML/network-policy checks and the ship checklist. The enforced `deploy-hold-image-pins` gate rejects the candidate API pin while #13231 and #13888 remain active and `approved_image` still names the legacy artifact. Once the unchanged preparation rule from #18445 is already on the PR base, it permits exactly the two immutable worker images only in `transaction-temporal-workers.yaml`; the worker PR cannot introduce or alter that authorization. Hold release requires separately reviewed owner changes with the release conditions and environment evidence recorded; changing `approved_image` alone does not remove a hold. The preparation PR must not modify or bypass either control and must remain a draft while its own exact-head checks or review are unresolved.

## Acceptance evidence

The PR records commands actually run and their results, plus the unexecuted live checklist above. Issue #13888 remains open until the environment rollout, routing/rollback evidence and eventual drainage are complete.
