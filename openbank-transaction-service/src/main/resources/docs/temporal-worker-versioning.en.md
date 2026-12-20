# Versioned payment workers

ADR-0355 changes the deployment contract. **Do not replace the existing mixed
API/worker image with SDK 1.40 before preparing retained workers.** New SDK workers
must enable versioning and provide an immutable identity; otherwise they refuse to
start. API-only replicas use `OPENBANK_TRANSACTION_WORKER_ENABLED=false`.

## Build and verify

```sh
./gradlew :openbank-transaction-service:test --tests '*PaymentWorkflowReplayTest' \
  --tests '*PaymentWorkflowImplTest' --tests '*PaymentWorkerVersioning*'
./gradlew :openbank-transaction-service:temporalLegacyReplay
python3 -m unittest discover -s openbank-transaction-service/deploy -p 'test_*.py'
```

The real-server test needs Docker. Its pinned Temporal CLI 1.8.2 image embeds server
1.31.2; the deployment manifest currently uses server 1.31.4. The test retains two
factories, holds an activity across each routing change and verifies which worker
executes subsequent journal and terminal activities. It also exercises the shared
producer's actual gRPC/metrics branch. Run an environment-specific probe on the
exact deployed server before routing real payments.

## Required worker configuration

| Variable | Meaning |
| --- | --- |
| `OPENBANK_TRANSACTION_WORKER_ENABLED` | `true` on retained workers, `false` on API replicas |
| `OPENBANK_TRANSACTION_WORKER_VERSIONING_ENABLED` | `true` on SDK 1.40 workers |
| `OPENBANK_TRANSACTION_WORKER_VERSIONING_DEPLOYMENT_NAME` | Stable deployment name, `payment-execution` |
| `OPENBANK_TRANSACTION_WORKER_VERSIONING_BUILD_ID` | Full Git SHA or 64-character image digest; never a mutable tag |

The renderer uses the image digest as the build ID. Each digest receives its own
Deployment and matching ingress policy; it never rewrites the previous Deployment.
Do not change code or image under an existing build ID. A worker name collision must
be resolved explicitly, not by replacing a retained image.

## Initial migration

Preparation and release are separate reviewed changes. First merge the `worker_preparation`
rule without any GitOps image diff; a rule cannot authorize its own pins. A successor PR may
then add only the named worker manifest containing exactly the retained legacy and candidate
immutable images. The legacy `approved_image`, both release conditions and the original mixed
API/worker Rollout remain unchanged. Candidate API pins, any third worker digest, and adding or
changing the preparation rule in the worker PR remain blocked.

After ordinary Argo sync, steps 1–3 and the environment-specific old-history compatibility probe
provide preparation evidence. They do not release either hold or authorize V22, candidate API
traffic, or production payment ramping. Establish the V22 writer/retry barriers separately.
Only after the deployed #13888 evidence and #13231 prerequisites are accepted may a separate
hold-release PR unblock #18408 and the owner-only routing sequence below. If preparation fails,
retain the original mixed API/worker Rollout and revert only the reviewed worker-preparation PR
through GitOps; do not delete workers with candidate-pinned executions, mutate routing, scale
workloads directly, or execute a V22/application rollback as a substitute.

1. Record the current immutable SDK 1.25.1 image and the environment's reviewed API
   pod template. Preserve that original image and its compatible configuration.
   Render a legacy retained worker with `deploy/render-retained-worker.py --legacy
   --source ENVIRONMENT_ROLLOUT --image LEGACY_IMAGE_AT_DIGEST`.
2. Review and deploy the rendered Deployment and NetworkPolicy through the existing
   private environment/GitOps process. Confirm legacy workflow and activity pollers.
   Retain the original API deployment during this preparation. The renderer disables the old
   image's removed `payment-scheme-accepted` consumer (ADR-0108); its topic and ACL must not be
   recreated for a retained worker. The disable key is mounted only on the legacy worker as an
   ordinal-500 `override.properties` file. Never use
   `MP_MESSAGING_INCOMING_PAYMENT_SCHEME_ACCEPTED_ENABLED`: SmallRye resolves that env spelling as
   `mp.messaging.incoming.payment.scheme.accepted.enabled`, discovers an unconfigured `payment`
   channel, and aborts startup with `SRMSG00071`. The renderer also sets
   `QUARKUS_FLYWAY_MIGRATE_AT_START=false` on every retained worker, legacy and candidate. A pinned
   worker never migrates and never validates its shorter migration history against the newer
   backward-compatible schema. Every migration must therefore stay compatible with all retained
   workers, and the tables a new worker needs must exist before it is deployed. Do not use
   Flyway repair to hide those newer rows. The same restart boundary applies to
   the original mixed API/worker while it retains the SDK 1.25.1 image after V22–V28 have committed:
   keep `QUARKUS_FLYWAY_MIGRATE_AT_START=false` on that old Rollout until its reviewed replacement.
   The renderer replaces any inherited value of this switch.
3. Render a second worker from the new SDK 1.40 image, omitting `--legacy`. Confirm
   its deployment version and both task-queue pollers in Temporal before routing.
   This worker has no API Service, disables scheduled/outbox work and uses the
   existing database, policy, TLS and secret references. Check environment egress
   permissions and management scraping explicitly.
4. Verify the immutable original histories replay, then use Temporal deployment
   ramping and inspect execution version information. Set the new version Current
   only after the pilot succeeds. Existing unversioned histories can migrate on
   their next task, so their compatibility is required too. Do not send invented
   wake-up signals: PaymentWorkflow has no such signal handler.
5. Update API replicas with `OPENBANK_TRANSACTION_WORKER_ENABLED=false` before
   introducing the SDK 1.40 API image. Their outbox dispatcher remains enabled only when
   no separately deployed cutover pause applies; during that pause it remains `false`.
   HTTP rollout percentages are independent from Temporal routing percentages.
6. Keep the legacy worker until all relevant executions have migrated or completed
   and server-side task/poller evidence confirms it is no longer required.

Generated YAML contains environment configuration. Reviewed sandbox output belongs in
`openbank-infra/gitops/components/payments`; other environments may keep their generated
output in a private configuration store. The renderer deliberately has no apply or
garbage-collection command. Money-path review and deployment gates still apply; #13888
tracks the environment rollout evidence.

## Sandbox activation checklist (owner-only)

The GitOps change is preparation, not execution. It does not release #13231/#13888,
approve a held image, mutate Temporal routing or promote the API Rollout. The following
steps require a separate owner authorization after merge and Argo sync. Record their
outputs in #13888; none has been performed by the manifest change.

Precondition for routing: every migration of the candidate image is present and successful
in `flyway_schema_history`. If one is missing, stop. Neither the retained worker nor the
paused API Rollout applies it.

1. Confirm `transaction-worker-legacy-4098cd84fd6c` and
   `transaction-worker-b776da75fb77` are Available with one ready replica, zero restarts
   and the exact `imageID` digest from their manifests. Confirm their database, Kafka,
   OIDC, TLS and OPA connections and `/q/metrics` scrape through the existing fleet
   PodMonitor. Neither worker may appear in the stable or canary API Service endpoints.
2. On the deployed Temporal server, describe both workflow and activity task queues.
   Require an unversioned poller for the legacy worker and the candidate version
   `payment-execution/b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae`
   with both workflow and activity pollers. Read-only examples:

   ```sh
   temporal --address temporal-frontend.temporal.svc.cluster.local:7233 \
     --namespace openbank-payments task-queue describe \
     --task-queue openbank-payment-execution --task-queue-type workflow --select-unversioned
   temporal --address temporal-frontend.temporal.svc.cluster.local:7233 \
     --namespace openbank-payments task-queue describe \
     --task-queue openbank-payment-execution --task-queue-type activity --select-unversioned
   temporal --address temporal-frontend.temporal.svc.cluster.local:7233 \
     --namespace openbank-payments worker deployment describe-version \
     --deployment-name payment-execution \
     --build-id b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae
   ```

3. Replay every immutable original history and run an environment-specific probe that
   migrates an existing unversioned history on the deployed server. The container test's
   server 1.31.2 is not evidence for deployed server 1.31.4. Do not send an invented
   wake-up signal; `PaymentWorkflow` has no such signal handler.
4. Start with a 5% ramp only after all checks above pass. Inspect new execution
   versioning information and payment outcomes before increasing the ramp. Set Current
   only after pilot acceptance. Never add `--allow-no-pollers` or
   `--ignore-missing-task-queues` to bypass the server's safety checks.

   ```sh
   temporal --address temporal-frontend.temporal.svc.cluster.local:7233 \
     --namespace openbank-payments worker deployment set-ramping-version \
     --deployment-name payment-execution \
     --build-id b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae \
     --percentage=5
   temporal --address temporal-frontend.temporal.svc.cluster.local:7233 \
     --namespace openbank-payments worker deployment set-current-version \
     --deployment-name payment-execution \
     --build-id b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae
   ```

5. The Rollout's first step is an indefinite pause, so Argo sync introduces no candidate
   API traffic. Only after Temporal routing acceptance, promote that pause and each later
   observation pause explicitly:

   ```sh
   kubectl argo rollouts promote transaction-service -n payments
   ```

   Verify candidate API pods have `OPENBANK_TRANSACTION_WORKER_ENABLED=false`, Temporal
   client enablement remains true and exactly one effective `OPENBANK_OUTBOX_DISPATCH_ENABLED=false`.
   While the separate cutover pause applies, transactional writers continue to accumulate
   outbox rows without dispatching them. Only the separate re-enable PR may restore dispatch
   after outbox-v2 is deployed and no v1 API pod remains. HTTP canary percentages never
   substitute for Temporal routing percentages.
6. Keep both worker Deployments and images. For each candidate version, require
   server-side `Drained` status from `worker deployment describe-version`, no remaining
   pinned executions and no pending activities before retirement. For the unversioned
   legacy worker, require equivalent server-side evidence that no unversioned execution
   or pending activity remains. Zero HTTP traffic, zero recent logs and a completed
   Argo Rollout do not establish drainage. Keep image artifacts for the history
   retention/recovery window even after scaling a worker down.

### Routing rollback during this migration

While ramping, stop new candidate starts by setting the same ramping build ID to
`--percentage=0`. If the candidate already became Current, return new starts to the
retained unversioned worker:

```sh
temporal --address temporal-frontend.temporal.svc.cluster.local:7233 \
  --namespace openbank-payments worker deployment set-current-version \
  --deployment-name payment-execution --unversioned
```

This rollback changes routing for new starts only. Executions already pinned to the
candidate still require its workers. Do not delete the candidate worker, reset histories
or move them to an incompatible SDK. Retain it until server-side drainage or prepare a
separately reviewed compatible recovery version.

## Synthetic outbound cover

Both retained payment worker lanes must use the scoped Balance reservation route for an outbound synthetic fixture. The reservation request binds the Idempotency-Key header to the stored transaction reference. The activity requires an explicit synthetic response before posting to Ledger. The reservation ID remains the release activity input. Balance derives origin from the durable reservation.

Use a new candidate image digest for this caller change. Before the pilot, verify the approved synthetic source scope and the synthetic Ledger and Balance projection paths.

## Subsequent rollout and rollback

Deploy the next immutable version alongside the previous one, but only once every
migration of its image is present and successful in `flyway_schema_history`. If one is
missing, stop: the worker does not apply it. Use the Temporal
worker-deployment CLI to ramp or change Current, with the intended namespace and
deployment explicitly selected. Verify both workflow and activity pollers; do not
bypass missing-task-queue or missing-poller checks.

Rollback routes **new starts** to the retained known-good version. Executions pinned
to the newer version still need its workers. Preserve them until they drain, or
prepare a separately reviewed compatible recovery version. Resetting workflows or
moving histories to an incompatible SDK is not part of this rollback procedure.

Before deleting a retained Deployment, establish server-side drainage, no remaining
pinned executions and no pending activities for that version. Zero HTTP traffic,
zero recent logs and a completed Argo Rollout do not establish drainage. Keep image
artifacts for the history retention/recovery window even after scaling workers down.
