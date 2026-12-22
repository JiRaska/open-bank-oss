# Automated DR restore-and-verify

The quarterly and manually dispatchable `.github/workflows/dr-restore-verify.yml`
uses the cluster-attached DR runner. It restores the ledger backup into a temporary
namespace, starts the ledger check workload and requests its trial balance. Missing
cluster access fails the job; a skipped restore is not successful evidence.

## What the current check establishes

A successful run establishes that this ledger backup could be restored, the check
workload became ready and the selected fiscal year's trial balance returned the JSON
boolean `balanced: true`, the requested fiscal year, a positive account count and
finite, positive, equal debit/credit totals. It recomputes totals from the account
lines, checks balance within each currency, rejects duplicate account/currency lines
and verifies the distinct account count. Empty years fail this evidence check, even
though they are valid results for the general ledger API. Select a year with known activity.
The job records elapsed time from restore start through that response. It does **not**
measure RPO, prove that every expected posting survived, or prove consistency with balances,
transactions, settlements and pending events. An incomplete ledger can still have positive
balanced totals. Do not treat this check alone as full money-path
recovery evidence or a measured customer-facing RTO.

## Execution and cleanup

The workflow creates `dr-verify-<run-id>-<attempt>` and records whether it created that
namespace. Cleanup deletes only a namespace created by the current attempt; a naming
collision must fail without deleting the existing namespace. It stops and reaps the
port-forward process on success and failure. Namespace deletion has a bounded wait;
a deletion error fails the run instead of hiding an orphaned restore namespace.

After a verified balance and successful teardown, the workflow uploads
`dr-restore-receipt-<run-id>-<attempt>`. The JSON records the elapsed check duration,
whether it met the 30-minute threshold, and the completed checks. It omits ledger
amounts, account identifiers and credentials. RPO is recorded as unmeasured.
The workflow requests 90 days of artifact retention. The DR log needs the dated receipt
before expiration to carry evidence across quarters.

Before creating the restore namespace, the workflow requires the live Rollout image
reference to be pinned by `@sha256:`. After the check Deployment is ready, it selects
exactly one non-terminating Ready pod matching that Deployment's selector, confirms the
pod is controlled by a ReplicaSet and runs the requested image, and forwards to that pod.
The runner cannot read ReplicaSets, so this does not prove the full ReplicaSet-to-Deployment
owner chain. It reads the same Pod again after validating the response and requires its UID,
container ID and image digest to be unchanged. The receipt records the requested spec digest
and repository-qualified runtime `imageID` digest separately. They may differ when the spec
digest names an OCI index and the runtime reports a platform manifest. Nothing resolves
the index to its platform children, so the receipt records
`runtime_digest_equivalence: "unverified"` rather than claiming the two match. If the runtime exposes only a config hash or no repository digest, or
the Pod changes during the check, the workflow fails without publishing a verified receipt.
Only the digest values are retained, not registry names, image references, pod names or
namespaces. The receipt also records the GitHub event (`schedule` or `workflow_dispatch`),
run/attempt, source commit, verified result and a namespace-deleted value derived from the
cleanup having actually deleted the namespace. Its elapsed value is the
restore-start-to-trial-balance response interval, not a customer-facing RTO; an interval over
the 1800 s target fails the job and no receipt is retained. The artifact digest GitHub reports
for the upload is a GitHub-side property of its artifact store: it identifies the bytes GitHub
holds for that run and attempt, and is not a signature this workflow produces or verifies.

The manifests live in `openbank-infra/gitops/dr-restore-templates/`. The ledger image is
read from the existing Rollout. The check connects directly to the generated Deployment,
which has no Service. HTTP connection retries allow the port-forward listener to start;
a fixed delay does not prove readiness. Database restore and workload readiness retain
bounded Kubernetes waits.

The intended isolation is described in the template README. A deployment that merely
sets outbox dispatch off must not be assumed to disable all consumers, schedulers or
outbound clients. Verify actual startup, authorization, network isolation and side
effects before accepting a live drill. Local orchestration tests exercise shell control
flow with fake Kubernetes/HTTP boundaries; they neither restore data nor prove isolation.

## Local synthetic recovery

Use a fresh Ledger fast-jar from the checkout being tested. The standalone
smoke test runs `pg_dump` on a generated fixture and `pg_restore` on a separate
database. Both PostgreSQL containers have no network. The Ledger JVM joins
only the target's loopback namespace, with scheduled writes, dispatch and
startup migrations disabled. The test reuses the temporary viewer credential
helper and authenticates a trial balance scoped to synthetic postings.

```bash
./gradlew :openbank-ledger-service:quarkusBuild
python3 .github/scripts/dr-check-synthetic-local.py
```

Docker and Python 3 are required. The default pinned PostgreSQL and Java
references in the script were tested on ARM64. Preload those exact references in
your Docker daemon before running. For another platform, provide compatible
digest-qualified references with `--postgres-image` and `--java-image`.
The script uses `--pull=never`, no cloud credentials or cluster access,
and cleans up the temporary archive, credential files, containers and volumes.

Run the same check with PostgreSQL point-in-time recovery to verify WAL replay:

```sh
python3 .github/scripts/dr-check-synthetic-local.py --mode pitr
```

The PITR drill takes a physical base backup before inserting the 120 fixture
journals. It archives WAL through a 121st journal, then recovers a separate
PostgreSQL container to a named restore point between the two commits. The
target must finish recovery, retain all 120 journals and exclude the later
journal even though its WAL segment reached the archive. The default logical
mode continues to verify the dump and restore path.

Both modes capture the source revision, pinned images, exact snapshot-to-restore
totals and independently measured database and application readiness times.
Every generated posting must balance in its currency. The posting hash and
idempotency links must match, and the authenticated synthetic trial balance
must return the exact restored totals. The local PITR drill uses PostgreSQL
and a filesystem archive. Operational RPO, CloudNativePG and object-store
backup access, the scheduled restore and cross-service recovery require their
own evidence under #8347.

## Remaining production proof

- Run the restore with verified least-privilege backup access and isolated network paths.
- Capture a known source watermark and verify retained records, not only balanced totals.
- Measure RPO against the chosen recovery point and the agreed acceptance threshold.
- Restore and reconcile the whole money path, including replay/deduplication and pending
  outboxes, without sending effects into live payment or notification systems.
- Record measured recovery times, consistency checks and drill artifacts in the DR log.

The quarterly schedule is a trigger, not evidence these acceptance conditions passed.

## Check workload network boundary

The trusted Kyverno namespace bootstrap (CEL `GeneratingPolicy`
`ledger-dr-check-network-isolation`) creates `ledger-dr-check-isolation` for
new `dr-verify-*` namespaces. A second `GeneratingPolicy` creates the ExternalSecret
that gives the read-only checker role a random per-run password from an ESO
`Password` ClusterGenerator (details in the template README). The DR runner has only `get` permission for that
policy name, no network-policy write permission. It polls up to 60 times, two
seconds apart, with a five-second API request timeout, before creating any restore workload. Missing bootstrap fails the drill
and cleans up the attempt's namespace; the runner cannot grant itself access.
The deployed chart's background controller already owns network-policy generation;
this change adds no controller permission or scanner exception.

The generated policy selects only the ledger check pod, denies pod ingress and
allows egress only to the same namespace's restored CNPG pods on TCP 5432 and
kube-system DNS pods on TCP/UDP 53. CNPG pods are not selected, so backup access
requires its own boundary. The check pod mounts no Kubernetes API token.

Creation is not proof that the CNI has programmed the policy. The cluster's
standard enforcement mode can initially allow traffic while rules are installed.
A live drill must prove enforcement from startup and actual DNS/database access;
neither these manifests nor fake-boundary tests establish runtime isolation.
Startup, authorization, write isolation and full money-path recovery remain open.
Port-forward and kubelet readiness are not pod-to-pod ingress tests.
