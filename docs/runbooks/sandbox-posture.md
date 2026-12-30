# Sandbox posture scans and EKS access

## Deployment and evidence

Warm the pinned image tag through the existing Docker Hub ECR pull-through cache and
verify that the cached image index matches the pinned digest. Apply the reviewed
sandbox platform stack through the Platform OpenTofu workflow on main.
The CronJob runs daily at 04:23 UTC and uses EKS Pod Identity for AWS configuration reads.
Its Kubernetes role can read pods in Ledger. The only scanner write permission is
`PutObject` in the dedicated posture evidence bucket. The bucket blocks public access,
uses server-side encryption and expires evidence after 30 days. Its policy denies
report reads from CI roles, including the account-wide read-only plan roles.

From an authorized management path, create a one-off Job from the CronJob after apply.
Verify the Job completes and use an authorized Identity Center AdministratorAccess session to check for both OCSF
reports and a complete summary in the same run prefix. An incomplete scan is a Job
failure. A requested check that returns no findings is also treated as incomplete: the
OCSF output lists findings only, so a check that ran against zero resources cannot be told
apart from one that failed silently, and the scan fails closed. The namespace has a
default-deny ingress NetworkPolicy and enforces the restricted Pod Security level. Prowler findings and scanner errors are evidence even when the Job succeeds
or fails respectively. GitHub artifacts and job summaries carry no scan results.

## Scan scope and rollout verification

The AWS profile runs against the sandbox EKS cluster, database backup bucket and evidence bucket.
Each target gets a separate check result. The Kubernetes profile checks pod privileges in the
namespaces declared in `posture-namespaces.json`. This includes the namespaces hosting Keycloak,
OpenBao, Kafka, Temporal, Argo CD, Kyverno and observability. The scanner can read pods in those
namespaces. The checks measure pod configuration and the AWS controls shown in the report.

After the platform apply, confirm that every configured namespace exists and that the scanner
service account can list pods in each. Start one scan job from the deployed CronJob and wait for
completion before starting the overview job. Open Private reports and verify the scan date, all
eight namespace scopes and the AWS results for both S3 buckets and EKS. The first new overview
requires a complete scan with the new target keys. The previous report remains available until
that scan is published.

For rollout rollback, revert the scan and projector together so both use the same summary keys.
The reviewed overview and its compliance matrix remain available through both versions.

## Daily overview in the admin console

The console page `/tools/posture-reports` reads one Secret with two documents. It shows the daily one
while the review it was merged with is still the published review, and the review otherwise:

| Key | Written by | Content |
|---|---|---|
| `overview.json` | the full review | every finding with its triage, CIS gaps, fixes |
| `overview-daily.json` | the `posture-overview` CronJob, 05:23 UTC | the checks of the daily scan, plus the review it was merged with |

The daily scan measures only a few checks. The projector therefore updates or closes only the
findings those checks measure. All other findings, the count of unverified checks, the CIS gaps and
the fixes are carried over from the review, and the page shows them with the date of that review.
The full matrix also comes from the review and carries its own date.

- An incomplete scan never replaces the overview. The projector uses the newest complete scan
  that is newer than the review, and projects it again when the review changes. After 48 hours
  without a complete scan the page warns and the job fails.
- Triage follows a finding only while it stays open under the same ID. A new or reopened finding
  has no triage. Triage in a newer or republished review replaces the earlier text.
- The projector has its own identity. It can read `summary.json` of each scan and get and patch
  that one Secret. It cannot read raw reports, and it does not log identifiers.
- A check added to `prowler.py` needs an entry in `posture_overview.py`; a unit test fails without it.
  Reuse the ID of a reviewed finding only when the target is the same.

The Secret, its namespace and the console's read access to it are not managed by the platform stack.
Keep them when retiring the pilot scanner in that namespace, or move all three together.

## Platform checks and daily CIS evidence

The projector reads four named Kubernetes objects with resource-scoped GET permission. It publishes
status and time without copying object contents into the report.

| Source | Measured evidence |
|---|---|
| Keycloak Deployment | HTTPS certificate and key file settings in the pod template |
| Strimzi Kafka resource | mTLS configured on every listener and explicit default-deny simple ACL authorization |
| OpenBao Argo CD Application | TLS required in the Helm values carried by the Application |
| Ledger CNPG Cluster | Operator reports a completed base backup in the past 30 hours |

A read failure or missing operator backup timestamp is unknown. Configuration checks do not prove
a running TLS handshake or validate individual role assignments, KafkaUser ACLs, OpenBao audit
devices or successful restore. The CNPG check covers only Ledger.

The matrix page shows daily CIS evidence alongside the full reviewed snapshot and download. The
projector starts with the versioned mappings in `posture-cis-mappings.json`. A full review can
provide an explicit `cisMappings` array for its benchmark editions. Each mapping names the
benchmark, control, required scanner checks and target scopes. It may declare `fullScope: true`
only after review confirms these requirements cover the complete control. Any measured failure
renders as failed. A clean subset renders as partial. No measured target renders as unknown.

The pinned Prowler image publishes the AWS 7.1.0 benchmark under the filename
[`cis_7.0_aws.json`](https://github.com/prowler-cloud/prowler/blob/5.55.0/prowler/compliance/aws/cis_7.0_aws.json).
Control 3.1.4 remains partial. The daily profile measures the two explicit buckets. The
account-level check and fleet-wide bucket coverage still need evidence.

The daily table reads all requirement IDs and upstream check mappings from the pinned AWS,
Kubernetes and GitHub catalogs. Missing catalogs are displayed explicitly. Unmeasured and
unmapped rows remain without evidence. A measured subset can report partial evidence or a
failure. Passing the entire control requires a reviewed mapping with complete target scope.
The existing reviewed totals and downloadable evidence still describe the reviewed snapshot.

## Additional runtime evidence

- Keycloak uses the existing live realm drift result. Both realms must have fresh role and
  assignment evidence. Its original scope excludes human client roles and group membership.
- Kafka checks the reconciled Kafka UI user against its read-only ACL policy. A second check
  lists KafkaUser resources in Messaging for the sandbox cluster, flags wildcard resource writes
  and reports how many users passed, failed or lack fresh reconciliation. The projector does not
  read credentials or change ACLs. ACLs created directly on brokers are outside this source.
- OpenBao checks for enabled audit devices using the dedicated `posture-audit-reader` Kubernetes
  role. Deploy the reviewed `sandbox-openbao` policy and auth role before expecting a result.
  The token expires after 60 seconds and can only read the audit inventory path. The collector
  publishes only status and observation time. An enabled device does not prove delivery or retention.
- The Ledger restore evidence comes from the existing scheduled or owner-dispatched restore drill,
  after verification, cleanup and artifact upload. Only the DR runner may patch the named
  evidence ConfigMap. An absent or older-than-100-day receipt is unknown.

After the platform and OpenBao applies, verify the audit collector's CronJob in `vault`. Check
Private reports for the new platform evidence after a complete Prowler run and projection.
Dispatch a reviewed DR drill on main if a new receipt is needed. Confirm that the restore
performed the trial balance check and removed its temporary namespace before accepting the result.

The daily Kubernetes v1.12.0 evidence for 5.2.2 remains partial. The daily scan observes running
pods in selected namespaces. It does not exercise admission or measure the rest of the cluster.
The requirement and audit scope are described in the
[Prowler benchmark registry](https://registry.prowler.com/compliances/kubernetes/cis_1.12.0_kubernetes).

## EKS endpoint rollout

The Platform OpenTofu preview and apply jobs use GitHub-hosted runners and connect
directly to the Kubernetes API through the Kubernetes, Helm and kubectl providers.
The apply role uses workflow-bound GitHub OIDC. In-cluster Argo CD does not prove that
these external jobs, or operator workstations, can use a private-only API.
The existing runner pool accepts PR workloads and does not provide an isolated
management route for the platform apply identity.

1. Apply the additional control-plane logging independently. The public endpoint
   remains available while management routes are verified.
2. Establish an authorized private network route for the platform preview and apply
   jobs and the operator. Preserve the existing OIDC subjects and role separation
   when choosing the CI execution environment.
3. For each of the three identities, use its normal credentials to confirm private
   DNS resolution and HTTPS reachability, then perform an authenticated Kubernetes
   read over that private path. For platform preview, also require a successful
   platform plan. For platform apply, use a read-only preflight with the actual apply
   identity and verify its required Kubernetes authorization. Record the results
   privately before changing endpoint access.
4. Set the repository variable `SANDBOX_EKS_PRIVATE_ENDPOINT_ONLY` to `true` only
   after those checks pass. Inspect the substrate plan and apply from main. Verify
   the same three paths again. As a rollback, set the variable to `false` and use
   Substrate OpenTofu, whose AWS control-plane path is independent of Kubernetes API
   reachability. Keep concrete network details and execution evidence private.

## Agent integration

Use the existing Temporal devops-agent analysis and human approval path (ADR-0119).
Feed it deterministic deltas of the projected check counts in `summary.json`.
Compare complete runs, using provider and check ID as stable keys. Route missing or
incomplete scans to operational health. Let the model explain a new finding or
propose a draft change with the check ID and rollout prerequisites. Grant the agent
access only to the summary projection, with its own identity and a fixed input
schema. Raw OCSF and scanner logs can contain resource identifiers and untrusted
strings. Human review remains the approval point for infrastructure changes.
