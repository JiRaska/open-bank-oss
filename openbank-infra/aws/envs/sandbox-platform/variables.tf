variable "cert_manager_version" {
  type = string
  # One minor at a time, latest patch each (cert-manager upgrade guide), toward
  # 1.21 — the first line supporting EKS 1.36 (#10893):
  # v1.16.2 -> v1.17.4 -> v1.18.6 -> v1.19.6 -> v1.20.4 -> v1.21.2, each step
  # merged AND applied (Platform OpenTofu workflow_dispatch) before the next.
  # crds.enabled=true, so the chart upgrades the CRDs with each step.
  #
  # v1.18: default privateKey.rotationPolicy flips Never -> Always. Reviewed
  # every Certificate/ClusterIssuer in this tree (#11146): the root CA
  # (openbank-sandbox-ca, gitops/components/platform/clusterissuer.yaml) is
  # already pinned rotationPolicy: Never explicitly (#11124); the three
  # ingress-shim Certificates with mobile SPKI pinning (customer.open-bank.tech
  # /customer-edge, kc.open-bank.tech/keycloak, rum.open-bank.tech/rum-gateway,
  # the last fixed in #11152) already carry the
  # cert-manager.io/private-key-rotation-policy: "Never" annotation. The other
  # Certificates are internal mTLS leaves trusted via the openbank-ca chain,
  # not pinned to a leaf public key, so picking up the new Always default on
  # renewal is harmless for them.
  #
  # v1.19 (#11157): install v1.19.1+ only (v1.19.0 has a known unexpected-
  # renewal bug, github.com/cert-manager/cert-manager/issues/8158, fixed in
  # 1.19.1) — v1.19.6 is the latest 1.19.x patch. ACME client metrics dropped
  # the high-cardinality `path` label for a bounded `action` label (n/a: this
  # tree has no dashboard/alert referencing `acme_client_request_*{path=...}`,
  # grepped fleet-wide). The `cert-manager-edit` ClusterRole loses create on
  # challenges.acme.cert-manager.io and create/patch/update on
  # orders.acme.cert-manager.io as of 1.19.6 (security hardening) — n/a: no
  # RBAC binding in this tree references cert-manager-edit or creates those
  # resources directly; only the controller itself does, via its own
  # ClusterRole. No Certificate/ClusterIssuer API field removals/renames, no
  # Helm values shape change for our `helm_release.cert_manager` block.
  #
  # v1.20 (#11158): v1.20.4 is the latest 1.20.x patch (checked GitHub
  # releases 2026-09-27: v1.20.0..v1.20.4, no later tag). Supported Kubernetes
  # range is 1.32-1.35 (cert-manager.io/docs/releases) — our sandbox control
  # plane is 1.35, in range. v1.20.3 restates the same cert-manager-edit
  # ClusterRole restriction noted above (GHSA-8rvj-mm4h-c258) — still n/a,
  # same grep as v1.19. Default container UID/GID moves 1000/0 -> 65532/65532
  # (chart default, not pinned by any `set` here) — the cert-manager namespace
  # carries no pod-security-admission label (create_namespace=true, no PSA
  # annotation applied), so nothing enforces the old UID; n/a. The
  # DefaultPrivateKeyRotationPolicyAlways feature gate reaching GA (no longer
  # disable-able) only changes the *default* for a Certificate with no
  # explicit policy — it does not override the three annotation pins above,
  # which set the field directly. No CRD field removals/renames, no Helm
  # values shape change for our `helm_release.cert_manager` block, no new
  # required flags.
  #
  # v1.21 (#10893 step 5/5): v1.21.2 is the latest 1.21.x patch (checked
  # GitHub releases 2026-09-27: v1.21.0-alpha.0/.1, v1.21.0-beta.0, v1.21.0,
  # v1.21.1, v1.21.2, no later tag). Supported Kubernetes range is 1.33-1.36
  # (cert-manager.io/docs/releases) — the first line covering BOTH our
  # current sandbox control plane (1.35) and the #10893 target (1.36), so no
  # further minor bump is required once the cluster moves.
  #
  # Reviewed the v1.21.0 release notes, the v1.21.1/v1.21.2 patch notes and
  # the upgrade guide against this tree:
  # - Helm chart drops the default tokenrequest Role/RoleBinding
  #   ("serviceaccounts/token: create") — n/a, no `serviceAccountRef` in this
  #   tree points at the cert-manager controller ServiceAccount; every
  #   Issuer/ClusterIssuer here authenticates via CA secret, ACME account
  #   secret, or EKS Pod Identity (Route53), never a projected token bound to
  #   this SA.
  # - `cert-manager-edit` ClusterRole Challenge/Order restriction — same
  #   change already reviewed for v1.19.6/v1.20.4; still n/a (no binding
  #   references it, nothing here creates ACME challenges/orders directly).
  # - Helm values removed: `prometheus.servicemonitor.targetPort`,
  #   `prometheus.servicemonitor.path`, `prometheus.podmonitor.path`; metrics
  #   Service port renamed `tcp-prometheus-servicemonitor` -> `http-metrics`
  #   — n/a, `helm_release.cert_manager`'s `set` block here only configures
  #   `crds.enabled` and the three DNS-01 `extraArgs`; no `prometheus.*` key
  #   set, and no ServiceMonitor/PodMonitor manifest in `gitops/` selects the
  #   old port name (grepped fleet-wide).
  # - `enableGatewayAPI`/`enableGatewayAPIListenerSet` deprecated in favor of
  #   `gatewayAPI.enabled`/`gatewayAPI.enableListenerSet` (backward
  #   compatible) — n/a, no Gateway API resources in this tree (all 4
  #   ClusterIssuers are DNS-01/CA only) and neither old nor new key is set.
  # - `ServerSideApply` feature gate deprecated for cainjector (now
  #   unconditional) and `CAInjectorMerging` promoted GA — n/a, neither
  #   feature gate is referenced in `extraArgs` here.
  # - v1.21.2 (security patch): Go 1.26.8 + crypto/TLS/XML dependency bumps,
  #   ACME response bodies capped at 16 MiB and no longer reflected into
  #   Issuer status/Events, restricted ambient AWS credentials for
  #   *namespaced* Vault Issuers — n/a to the last one, this tree has no
  #   Vault issuer; the response-body and DoS fixes are strict hardening, no
  #   manifest change needed. Also fixes a DNS-name de-dup bug for Gateway
  #   listeners sharing a Secret (n/a, no Gateway API here) and an HTTP-01
  #   cleanup failure when the solver pod is already gone (n/a, DNS-01 only).
  # - Known v1.21.0 issues (controller crash-loop with
  #   `renewal.policy: Disabled`, stuck Issuer/ClusterIssuer reconciliation,
  #   ACME event log spam) are all fixed by v1.21.2, which is why this pins
  #   .2 rather than .0/.1 — checked no Certificate in this tree sets
  #   `renewal.policy: Disabled` (grepped fleet-wide; none do).
  # - No Certificate/ClusterIssuer/CertificateRequest CRD field
  #   removals/renames that this tree uses; the three SPKI-pinned mobile
  #   hosts (customer.open-bank.tech/customer-edge,
  #   kc.open-bank.tech/keycloak, rum.open-bank.tech/rum-gateway) keep their
  #   explicit `cert-manager.io/private-key-rotation-policy: "Never"`
  #   annotation, which no default-flip in any version can override (verified
  #   still present on `origin/main`). No Helm values shape change for our
  #   `helm_release.cert_manager` block beyond the removed `prometheus.*`
  #   keys (unused here), no new required flags.
  default = "v1.21.2"
}

variable "karpenter_version" {
  description = "Karpenter Helm chart / app version (OCI public.ecr.aws/karpenter/karpenter)."
  type        = string
  # Must track the EKS control-plane version: Karpenter validates K8s compat at
  # startup and PANICS (CrashLoopBackOff) on a mismatch. The control plane moved
  # to 1.34 (#197) while this stayed 1.1.1 (max K8s 1.31), so Karpenter crash-
  # looped ~2h: no consolidation (idle on-demand nodes lingered) and no
  # provisioning (CI runner pods stuck Pending). Compatibility matrix: K8s 1.34
  # needs Karpenter >= 1.6 (karpenter.sh/docs/upgrading/compatibility). 1.12.1 is
  # the latest stable (min K8s 1.29, supports through >=1.35) so 1.34 is well
  # within range; the v1 CRDs are unchanged so the controller-only upgrade clears
  # the panic without CRD surgery. Bump this in lockstep whenever
  # envs/sandbox-substrate raises the cluster version.
  #
  # 1.12.1 -> 1.13.1 (#10893): EKS 1.36 needs Karpenter >= 1.13, and 1.13.1
  # still supports 1.35, so this lands BEFORE the control-plane bump — the order
  # that avoids a repeat of the crashloop above (controller never behind the
  # control plane). Upgrade guide: no breaking changes in 1.13. The CRDs DID
  # change (additive EC2NodeClass fields, list/map-type markers), and Helm never
  # upgrades crds/, so they are applied from karpenter-crds/<version>/ ahead of
  # the chart — a new version needs that directory vendored alongside this bump,
  # or the plan fails (a precondition on helm_release.karpenter) rather than
  # silently skipping the CRDs.
  #
  # 1.13.1 -> 1.14.1: 1.14 is the LTS line (upstream release notes: "Supported
  # until Jul 2027"), and its compatibility matrix lists K8s 1.36 as ">= 1.13",
  # so the running control plane stays in range. Upgrade guide for 1.14.0: "No
  # breaking changes" — DRA support, the opt-in Balanced consolidation policy and
  # opt-in preview instance types are all additive. The one CRD-level change is
  # a NEW CRD, autoscaling.x-k8s.io_capacitybuffers (Capacity Buffers graduate to
  # v1beta1), plus an added "Balanced" enum value on NodePool; both are vendored
  # in karpenter-crds/1.14.1/ and applied by kubectl_manifest.karpenter_crd
  # before the chart. The upstream getting-started IAM policy is unchanged
  # between v1.13.1 and v1.14.1 (whitespace-only diff), so karpenter-iam needs
  # no edit.
  #
  # 1.14.1 -> 1.15.0: the first line whose compatibility matrix lists K8s 1.37
  # ("1.15.x"); 1.36 stays in range (">= 1.13"), so this lands BEFORE the
  # control-plane bump to 1.37. Upgrade guide breaking items are all opt-in or
  # metric-only: Node Auto Repair (alpha, NodeRepair gate, OFF here) becomes a
  # voluntary disruption method; three metric label changes (lowercase `reason`
  # on karpenter_nodepool_allowed_disruptions / _nodes_consuming_budgets,
  # `consolidation_type` on the queue-failures metric, `unknown` error label).
  # CRD changes: NodePool budget `reasons` gains "Unhealthy", consolidateAfter
  # gains default 0s (we always set it), EC2NodeClass gains enclaveOptions and
  # spec.kubelet becomes a free-form map (our eviction* keys remain valid).
  # EC2NodeClassHashVersion v5 -> v6: the controller re-stamps the hash on every
  # NodeClaim that is NOT already Drifted instead of drifting it (see
  # nodeclass/hash/controller.go), so no fleet-wide roll is triggered by the
  # upgrade itself. Controller IAM: upstream adds ec2:RebootInstances, used only
  # by the alpha RebootForRepair gate (off), so karpenter-iam needs no edit.
  default = "1.15.0"
}

variable "argocd_version" {
  description = "argo-cd Helm chart version."
  type        = string
  # 10.20.12 ships Argo CD v3.6.6. The image tag is overridden in main.tf to
  # v3.6.7, the patch that closes GHSA-43vj-mr2c-f2gw and GHSA-32j2-vqvw-hj3m;
  # the chart has not yet moved its appVersion. Chart 10.x defaults
  # global.networkPolicy.create=true; main.tf pins it false (see there).
  # Apply is a manual sandbox-platform dispatch: merging this pin does not
  # roll the live control plane. Chart 10.13 adds a headless controller
  # Service, 10.17 drops the helm.sh/chart pod label and rolls every Argo CD
  # pod once, and 10.20 stops mounting the repo-server and Redis API token.
  # This install has no repo-server plugin and no controller Service today.
  default = "10.20.12"
}

variable "cnpg_version" {
  description = "CloudNativePG operator Helm chart version (cnpg/cloudnative-pg; chart 0.29.2 = operator 1.30.2)."
  type        = string
  # 1.30.x supports Kubernetes 1.34-1.36; 1.29.x (1.33-1.35) is EOL 2026-09-29.
  # 1.30 is the LAST minor with in-tree `barmanObjectStore` backups (removed in
  # 1.31): moving past 1.30 requires the Barman Cloud plugin migration first.
  # Chart 0.30.0 is operator 1.31.0 and must not be selected here.
  # There is no upstream chart for operator 1.30.3; pin that patch with
  # cnpg_operator_image_tag. Apply stays a manual sandbox-platform dispatch.
  default = "0.29.2"
}

variable "cnpg_operator_image_tag" {
  description = "CloudNativePG operator image tag. Chart 0.29.2 defaults to 1.30.2; 1.30.3 has no dedicated chart."
  type        = string
  # 1.30.2 rebuilt the operator Go binary (CVE-2026-78663). 1.30.3 is the
  # current 1.30 patch. Merging this pin does not roll the operator; apply
  # stays a manual sandbox-platform dispatch.
  # 1.30.3 changes the chart default operand image to 19.0-system-trixie for
  # clusters that name none; main.tf keeps POSTGRES_IMAGE_NAME explicit.
  default = "1.30.3"
}

variable "arc_controller_version" {
  description = "gha-runner-scale-set-controller Helm chart version."
  type        = string
  # Raised 0.9.3 -> 0.14.2 (2026-07-15): 0.9.3 (2024-06-25) predates a real upstream bug
  # (actions/actions-runner-controller#4091, "EphemeralRunner stuck in failed state if the
  # job it was allocated to is cancelled") fixed by #4239/#4260, first shipped in 0.13.0
  # (2025-10-16). Live-confirmed on this cluster: when a matrix job's assignment was
  # cancelled/superseded, the controller recreated a NEW pod bound to the SAME stale
  # EphemeralRunner CR/job claim rather than releasing it — surviving `kubectl delete pod`,
  # a listener restart, and a controller restart; only deleting the EphemeralRunner CR
  # itself (with a finalizer strip when it hung) actually cleared it. Took the latest
  # stable (0.14.2, 2026-05-22) rather than stopping at the minimum fix version — no
  # BREAKING/migration/CRD-manual-step notes in 0.13.1-0.14.2's release notes.
  #
  # 0.14.2 -> 0.15.1: 0.15.1 rebuilds the controller on Go 1.27.3. Helm installs
  # a chart's crds/ directory on first install only and never upgrades it, and
  # 0.15.1 changes those CRDs (AutoscalingRunnerSet status moves from runner
  # counters to phase). The 0.15.1 CRDs are vendored in arc-crds/0.15.1 as
  # one-line JSON (same objects as the chart YAML) and applied before the
  # controller, the same pattern as Karpenter. The runner
  # image stays the digest pinned in arc-runners.tf. Apply stays a manual
  # sandbox-platform dispatch.
  default = "0.15.1"
}

variable "keda_version" {
  description = "KEDA Helm chart / app version (kedacore/keda). Chart version == appVersion."
  type        = string
  # Scale-to-zero controller for the FinOps workload tiers (ADR-0057). Unlike
  # Karpenter, KEDA does NOT panic on a K8s version skew: it drives the stable
  # autoscaling/v2 HPA API and its own CRDs, so it tolerates a control plane
  # ahead of its tested matrix. Still track the EKS version on upgrades:
  # support matrix 2.19 = K8s 1.32-1.34, 2.20 = 1.33-1.35, 2.21 = 1.34-1.36.
  # 2.21 is the only release covering both the current 1.35 and the 1.36 target.
  # 2.21.2 is the 2.21 security patch (MySQL allowAllFiles reject, restricted
  # secret namespace check, metrics-server CA trust). The sandbox-platform
  # Helm release leaves permissions.operator.restrict.secret unset and does
  # not override certificates.autoGenerated, which the 2.21.2 notes leave
  # unchanged. Apply stays a manual sandbox-platform dispatch.
  default = "2.21.2"
}

# ---------------------------------------------------------------------------
# ARC runner scale set. Disabled by default: it needs a GitHub App credential
# that only the repo owner can mint in the GitHub UI. Once the App exists and
# its secret is created (see arc-runners.tf), flip this to true and apply.
# ---------------------------------------------------------------------------
variable "arc_runner_enabled" {
  type = bool
  # Flipped true 2026-06-01: GitHub App + arc-github-app secret created (ADR-0053).
  default = true
}

variable "github_config_url" {
  description = "GitHub repo the ARC runners register against."
  type        = string
  default     = "https://github.com/JiRaska/open-bank-oss"
}

variable "arc_min_runners" {
  description = "Warm runners kept on the openbank-build (PR-gating) scale set."
  type        = number
  # Raised 0 -> 1 (2026-06-01): rules.yaml ci_runners.warm_min_runners_lever permits minRunners>0
  # "only if a measured p95 queue SLO is missed" — a per-service build sat queued ~45 min behind a
  # concurrent push/PR workflow burst, which is a miss. One warm runner removes the Karpenter
  # cold-start (~1-2 min) from the critical merge path. Only the build set reads this var; batch and
  # deploy stay at 0 (true scale-to-zero). Idle cost = one small Graviton spot node.
  # Raised 0 -> 2 (2026-06-13, FinOps): warm node kept dind cached to eliminate NAT spikes.
  # Lowered 2 -> 0 (2026-06-13): ECR pull-through cache (PR #926) now serves docker:dind
  # from private ECR via the ecr.dkr VPC endpoint — zero NAT regardless of node warmth.
  # Warm pool rationale gone; runners-warm NodePool (arc-runners.tf) also set to 0 min.
  # Karpenter cold-start latency (~1-2 min) returns to the merge path — acceptable given
  # the cost saving (~$112/month for 2× c6g.xlarge on-demand).
  # TIME-BOXED TRIAL 0 -> 1 (2026-11-21, #16969): queue p90 ~17 min is dominated by a ~13 min
  # Karpenter reaction to Pending runner pods. One warm runner lands on the `runners` spot pool
  # (runners-warm stays at limits.cpu = 0), ~$0.057/h = ~$1.36/day. REVERT: set back to 0 on
  # 2026-11-22 and re-apply, regardless of the evaluation outcome; keep only via a new PR.
  default = 1
  # ADR-0389: overridable from repo variable TF_ARC_MIN_RUNNERS (platform-tofu.yml); the
  # range bounds what a variable edit can do without a PR.
  validation {
    condition     = var.arc_min_runners == floor(var.arc_min_runners) && var.arc_min_runners >= 0 && var.arc_min_runners <= 2
    error_message = "arc_min_runners must be an integer in [0, 2]."
  }
  validation {
    condition     = var.arc_min_runners <= var.arc_max_runners
    error_message = "arc_min_runners must not exceed arc_max_runners."
  }
}

variable "arc_max_runners" {
  description = "Max concurrent runner pods in the openbank-build scale set."
  type        = number
  # Raised 4 -> 8 (2026-06-01), 8 -> 12 (2026-06-04): with minRunners 0 /
  # scale-to-zero (ADR-0053) a higher cap is FinOps-neutral at idle (idle runners
  # cost $0) and only widens burst concurrency. At 8 a full-fleet PR backlog still
  # queued behind the cap; 12 drains it faster. Bounded by the runners NodePool
  # cpu limit (64) — 12 build + 4 batch runners ≈ 48 vCPU of pod requests, within
  # limit. Karpenter provisions the extra spot nodes on demand and consolidates
  # them away when the queue drains.
  # Lowered 12 -> 6 (2026-06-05, FinOps): each runner = 1× r8g.xlarge spot +
  # up to ~10 GB NAT traffic (Gradle deps, pre-cache-fix). 12 concurrent runners
  # caused 10-20 GB/h NAT peaks. 6 halves the burst cost while still draining a
  # 30-service fleet build in ~2 batches.
  # Raised 3 -> 6 (2026-06-13, FinOps): CodeArtifact IRSA is now wired (arc-runners.tf
  # openbank-build-runner SA, applied 2026-06-10). Maven Central deps route in-VPC via
  # CodeArtifact's S3 Gateway endpoint — no NAT charge. The original throttle (3 runners
  # to cap NAT at ~6 GB/h) is no longer necessary. 6 runners drains a full-fleet build in
  # ~2 batches vs ~3, shaving ~10 min off merge-to-green. Cap at 6 (not 12): each warm
  # runner keeps the on-demand node from consolidating; more than 6 would spill onto many
  # spot nodes and negate the warm-pool benefit.
  # TEMP raised 6 -> 8 (2026-07-15): ~55 concurrent agent branches drove a ~97-run,
  # 21h+-old backlog on `openbank-build` — services-ci.yml intentionally never cancels
  # a push-to-main lane (per-SHA concurrency group, issue #846), so none of that queue
  # is stale/cancellable, it's genuine backlog. NAT is no longer the constraint (see
  # 2026-06-13 note above) and minRunners stays 0, so this doesn't add idle cost — it
  # only shortens how long the existing backlog takes to drain.
  # TEMP raised 8 -> 12 (2026-07-15, same incident): the backlog turned out to be 229
  # individual openbank-build-labeled jobs (96 Services CI runs x their per-service
  # matrix), not ~97 — at 8 runners that's still a ~1-2h drain. 12 is the same value
  # already validated safe on 2026-06-04 (bounded by the runners NodePool cpu limit of
  # 64: 12 build + 0 batch runners, well within limit now that batch is at 0).
  # Reverted 12 -> 6 (2026-07-15, same incident, hours later): a separate GitHub Actions
  # Runner Scale Set bug surfaced mid-drain — the backend keeps redelivering stale
  # "job available" offers for matrix slots that were fail-fast-cancelled before ever
  # being created, so a large fraction of runner slots sit idle holding a phantom claim
  # instead of doing real work. Confirmed this survives pod delete, listener restart,
  # controller restart, and a full EphemeralRunner purge — it is NOT fixable from this
  # side (GitHub-side queue state), and a bigger pool does not mitigate it: more slots
  # just means more concurrent phantom holds, not more real throughput. Root cause
  # #1149 already stops new inert-push waste at the source, so paying for 12 idle-
  # capable spot runners no longer buys a proportional drain-speed benefit. Back to 6.
  #
  # Raised 6 -> 12 (2026-08-09, #4317 / ADR-0250). The 2026-07-15 revert above rested on
  # the phantom-claim bug, and that premise is gone: it was root-caused in #1152 to ARC
  # 0.9.3 and fixed by the arc_controller_version bump to 0.14.2, which is what runs.
  # Verified rather than assumed — all six runner pods were confirmed to be executing
  # real jobs (WORKER frames in the runner container log) while the listener reported
  # `"assigned job"=6 decision=6 min=0 max=6`. So the pool is genuinely saturated, not
  # holding phantoms, and extra slots now buy proportional throughput.
  # Measured backlog at the time of the change: 42 queued Services CI runs, p50 age 7.0h,
  # max 23.4h, per-build queue p50 85 min against 4-11 min of execution.
  # FinOps: this is close to cost-NEUTRAL, because raising concurrency does not raise
  # total runner-hours — the same ~17.4 runner-h/day of build work runs on more nodes for
  # less wall-clock (the only delta is per-node cold-start overhead, and the ECR
  # pull-through cache made that cheap). It is funded several times over by retiring
  # runners-warm in the same PR (~$197/month). Bounded by the runners NodePool cpu limit
  # of 64: 12 build x 4 vCPU = 48, plus 0 warm now, within limit.
  #
  # The "bounded by the runners NodePool cpu limit of 64" arithmetic above was wrong
  # (it counted build only, and assumed 4-vCPU nodes the pool did not enforce): 12
  # build pods alone reached 64 on 8-vCPU nodes. Since 2026-09-29 that limit is
  # DERIVED from the sum of every scale set's maxRunners (arc-runners.tf,
  # local.runners_nodepool_cpu_limit), so changing this value moves the cap with it.
  default = 12
  # ADR-0389: overridable from repo variable TF_ARC_MAX_RUNNERS (platform-tofu.yml); the
  # range bounds what a variable edit can do without a PR.
  validation {
    condition     = var.arc_max_runners == floor(var.arc_max_runners) && var.arc_max_runners >= 1 && var.arc_max_runners <= 16
    error_message = "arc_max_runners must be an integer in [1, 16]."
  }
}

variable "arc_deploy_max_runners" {
  description = "Max concurrent runner pods in the openbank-deploy scale set (post-merge ECR push + ArgoCD; low concurrency)."
  type        = number
  default     = 2
  # ADR-0389: overridable from repo variable TF_ARC_DEPLOY_MAX_RUNNERS (platform-tofu.yml); the
  # range bounds what a variable edit can do without a PR.
  validation {
    condition     = var.arc_deploy_max_runners == floor(var.arc_deploy_max_runners) && var.arc_deploy_max_runners >= 1 && var.arc_deploy_max_runners <= 4
    error_message = "arc_deploy_max_runners must be an integer in [1, 4]."
  }
}

# ---------------------------------------------------------------------------
# Stuck-runner reaper (ADR-0053 self-heal guard, see arc-runner-reaper.tf).
# ---------------------------------------------------------------------------
variable "arc_reaper_schedule" {
  description = "Cron schedule for the ARC stuck-runner reaper. Frequent enough that a leaked node is reclaimed within ~one window past the idle threshold; cheap (one tiny pod per run)."
  type        = string
  default     = "*/10 * * * *"
}

variable "governance_gh_pat" {
  description = "Fine-grained GitHub PAT used by the github provider to manage branch protection and environments (issue #282). Pass via TF_VAR_governance_gh_pat in CI; never stored in state. Required scopes: Contents:read + Administration:write + Environments:write on JiRaska/open-bank-oss."
  type        = string
  sensitive   = true
}

variable "arc_reaper_idle_threshold_minutes" {
  description = "A Running+jobless EphemeralRunner beyond its scale set's minRunners is reaped only after it has been idle this long. Must exceed the longest CI job (1-31 min, ADR-0053) so a healthy burst's not-yet-assigned runners are never killed."
  type        = number
  default     = 30
}

variable "keda_http_add_on_version" {
  description = "KEDA HTTP add-on Helm chart version (kedacore/keda-add-ons-http). The add-on installs the interceptor and HTTPScaledObject CRD that enable T1 (HTTP → 0) scaling without a synchronous-caller 5xx — the interceptor parks the first request while the deployment scales 0 → 1. Required by ADR-0083 pilot (product-catalog T1)."
  type        = string
  # 0.16.0 is the chart that can run the 0.16.1 images. Those images move
  # github.com/kedacore/keda/v2 to 2.21.1 and clear CVE-2026-77524, which the
  # 0.15.0 and 0.16.0 images still carry. Chart 0.16.0 alone is not the fix:
  # upstream did not re-release the chart for the patch, so images.tag must be
  # 0.16.1. Apply is a manual sandbox-platform dispatch.
  default = "0.16.0"
}

variable "arc_batch_max_runners" {
  # 0 parks the lane: its jobs queue with no error. Intended kill switch.
  description = "Max concurrent runner pods in the openbank-batch scale set (weekly scans/fuzz/perf; ADR-0277)."
  type        = number
  default     = 4
  # ADR-0389: overridable from repo variable TF_ARC_BATCH_MAX_RUNNERS (platform-tofu.yml); the
  # range bounds what a variable edit can do without a PR.
  validation {
    condition     = var.arc_batch_max_runners == floor(var.arc_batch_max_runners) && var.arc_batch_max_runners >= 0 && var.arc_batch_max_runners <= 8
    error_message = "arc_batch_max_runners must be an integer in [0, 8]."
  }
}

variable "arc_dr_max_runners" {
  # 0 parks the lane: its jobs queue with no error. Intended kill switch.
  description = "Max concurrent runner pods in the openbank-dr scale set (quarterly DR/chaos lanes; ADR-0277)."
  type        = number
  default     = 1
  # ADR-0389: overridable from repo variable TF_ARC_DR_MAX_RUNNERS (platform-tofu.yml); the
  # range bounds what a variable edit can do without a PR.
  validation {
    condition     = var.arc_dr_max_runners == floor(var.arc_dr_max_runners) && var.arc_dr_max_runners >= 0 && var.arc_dr_max_runners <= 2
    error_message = "arc_dr_max_runners must be an integer in [0, 2]."
  }
}
