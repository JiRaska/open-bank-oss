---
date: 2026-10-31
decision-status: proposed
delivery-status: partial
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [gitops, ci, supply-chain]
summary: "Image pins move to a bot-owned deploy/sandbox branch as a verified copy of main's manifests plus a kustomize image override; a deploy no longer merges a PR, never moves main and never waits on the merge train."
followup: "#14360 — owner bootstrap of deploy/sandbox, readers of pins on main, and every Application after admin-ui"
---

# ADR-0358 — Image pins live on a bot-owned deploy branch, not in main

## Context

ADR-0010 made ArgoCD the delivery mechanism and every Application tracks `main`
(`git grep -h 'targetRevision:' origin/main -- openbank-infra/gitops/apps openbank-infra/gitops/bootstrap`
prints 90 × `targetRevision: main`). A deploy is therefore a pull request into `main`:
`auto-deploy.yml` ("Open gitops PR", `base: main`) and `admin-ui-deploy.yml` ("Open GitOps PR
(auto-merge)", `base: main`) each rewrite an `image:` line under `openbank-infra/gitops/components/`
and open a bot PR.

ADR-0042 keeps `main-protection` strict (up-to-date branches) with no bypass actors, and ADR-0343
built the merge train around it. ADR-0343's own Consequences already name the cost: a deploy-bot PR
is a foreign merge that moves `main`. Every such merge leaves the strict-lane PR the train reserved
`main` for behind, and that PR re-runs the full fleet CI. The train therefore holds deploy PRs
behind reservations, and on top of that sit the deploy window (`deploy-window.py`), supersede churn
(`supersede-deploy-prs.sh`) and stale-pin verification. Measured 2026-10-30: an admin-ui change
merged at 16:41Z had not reached the cluster by 01:52Z the next day; three successive deploy PRs
(armed, green) were closed as superseded before any merged.

None of ADR-0010, 0042, 0044, 0236 or 0343 considers where the pin lives; ADR-0343's Alternatives
cover merge queue, strict on/off, serial rebase and `train/*` carriers, not a pin outside `main`.
This ADR is needed because the pin is the only thing a deploy changes, and it is the one thing
that has no reason to share `main`'s review and strict-CI contract — the image it names was
already built from a `main` commit that passed that contract.

## Decision

We will separate WHAT runs (manifests) from WHICH IMAGE runs (pins):

1. **Pins move to a bot-owned branch `deploy/sandbox`.** It holds one directory per component,
   `pins/<component>/`, and nothing else: `manifests/` is a verbatim copy of
   `openbank-infra/gitops/components/<component>/` at a `main` commit, `kustomization.yaml`
   lists those files and overrides the image (`images:` with tag and sha256 digest), and
   `pin.json` records `manifest_sha`, `image_source_sha`, image, tag, digest and a rollback flag.
2. **Applications read the pin as a single kustomize source.** `targetRevision: deploy/sandbox`,
   `path: pins/<component>`, same `repoURL` (so the existing repository credential is reused).
   Manifests are still authored and reviewed as PRs into `main`; the pin only ever carries a
   copy of a `main` commit, which the contract below proves byte for byte. A push to `main`
   that touches `components/<component>/` re-pins the manifests automatically (image kept),
   so a manifest change never waits for a person or for the next image build.
3. **The build bot commits the pin directly** to `deploy/sandbox` after the same checks it runs
   today (can-i-deploy, digest present, `deploy_holds` honoured, source is an ancestor of
   `main`). Signed commit, GitHub App identity. No PR, no deploy window, no supersede: a newer
   pin simply overwrites an older one, and an older build can never overwrite a newer pin
   (ancestry check against the pin already on the branch).
4. **`deploy/sandbox` is protected** by a ruleset: only the deploy App may push, signed commits
   required, no force-push, no deletion.
5. **Rollback is a commit** on `deploy/sandbox` restoring the previous pin, by the same App via
   `workflow_dispatch`, so it stays audited and signed.

Migration is per Application, admin-ui first, so a regression is bounded to one component.

### Platform runtime migration (Pyrra)

Pyrra's two Deployments are the first platform runtime migration. The existing mixed,
recursive observability Application continues to own all services, RBAC, network policies,
CRDs and SLOs. Only the two stateless Deployments move to a dedicated plain-directory
Application and `pins/pyrra`. The reviewed migration has four ordered checkpoints:

1. Apply `Prune=false` to both existing Deployments while the observability Application
   still owns them. Verify live resource UIDs, current image digests, readiness and the
   retention annotation before removing their declarations.
2. Move the two declarations, without changing either deployment specification or image,
   into a dedicated component and introduce its Application with automatic sync disabled.
   Verify the old Application has removed both from desired state, and the same live
   Deployments and ready replicas remain. Seed the protected branch from that reviewed
   component's existing image. A seed cannot change the image.
3. Point the new Application at the seeded pin and enable its normal sync policy.
   Verify the same UIDs, the new tracking IDs, readiness and application health before
   enabling unattended image promotion. Per-image direct promotion is restricted to
   the explicitly reviewed policy, immutable digest, verified signatures, SBOM, provenance,
   fresh signed Trivy receipt and monotonic build generation. Existing `deploy_holds`
   remain enforced. The rollback path restores only a historical signed pin and retains
   current reviewed manifests.

4. Review the activation policy explicitly, remove the temporary retention annotation only
   after the new Application has synchronized with the original resource UIDs, and re-pin
   the reviewed manifest change. No automatic image write is allowed before activation.

Automatic platform promotion is limited to compatible rebuilds of the same approved
upstream version. The platform writer independently verifies the registry tag-to-digest mapping, KMS signature,
SBOM and SLSA provenance binding the image to its exact reviewed main source and trusted
workflow run. A fresh, digest-bound signed Trivy receipt is required for every new image.
The receipt must be at most two hours old, its vulnerability database at most 24 hours old,
with zero fixable CRITICAL findings and no scan exception file. Unfixed findings remain
visible to triage and the existing mitigation controls. Version and Docker context changes
require a reviewed main change before promotion. The source run number and attempt form a
monotonic generation. The high-water generation survives rollback, so a queued older build
cannot undo a restoration. Exact pin equality does nothing. Every compare-and-swap retry
rechecks current reviewed manifests, policy, source freshness and deployment holds.
Rollback verifies a historical signed image, scans its exact digest against the current
vulnerability database, and records the new scan evidence in the signed pin metadata. The
rollback-check workflow performs these checks without writing the branch or minting its
writer token.

Measure each direct rollout from signed artifact availability through protected pin, both
ready Deployments at the exact digest and functional checks, then the fresh runtime rescan
covering the affected workloads. Pyrra currently uses its existing singleton terminate-first
rollout policy, so a short service interruption may occur during an image replacement.
Missing timestamps are reported as unknown. Other images
continue to use the ordinary reviewed PR and rollback path until explicitly onboarded.

The root Application is manually synchronized. Apply only the reviewed new Application
resource during the ownership handoff, and verify that the old Application has no pending
operation that could reapply the previous declarations. NetworkPolicies remain in their
reviewed original owner, with explicit policy ownership mapping and enforced selector
coverage. Drift and public-web-fetch readers recognize the exact reviewed pin source.

Changing a platform component's upstream version, workload shape or runtime policy is a
reviewed main change. Broader platform components keep their existing reviewed promotion
until their individual render and workload-ownership boundaries are proven.
The deploy-pin-sandbox environment accepts only the exact main branch and every
writer must fail on non-main before minting the App token. Existing repository-level
App secret references are unchanged; the environment branch restriction does not
isolate repository-level secrets. A dedicated environment-only writer credential and
corresponding App ruleset scope are required for independent key isolation. Existing
App-held credentials and branch protection remain the current trust boundary.

### Measured protected platform delivery

The Pyrra pilot completed a real native runtime refresh via
[platform-images run 50744679778](https://github.com/JiRaska/open-bank-oss/actions/runs/50744679778)
on 2026-12-21. The workflow recorded its signed artifact at 06:43:16 UTC and the
protected App writer completed the signed pin at 06:44:11 UTC (55 seconds). Both
Pods reported Ready at the new exact digest by 06:45:19 UTC (67 seconds after the
pin, 2 minutes 2 seconds after artifact availability and 5 minutes 49 seconds after
dispatch). Both Deployment UIDs remained the same, and the UI and controller metrics
endpoints returned HTTP 200 after replacement. The image generation advanced from
`[821, 1]` to `[846, 1]`; the App-signed commit
`a54ab682d59b8536a7a0af8742c150ce59d0e352` changed only Pyrra's pin metadata and
Kustomize image override. The GitOps PR job explicitly skipped the main image PR.
The preceding [manifest-only re-pin](https://github.com/JiRaska/open-bank-oss/actions/runs/50744450150)
propagated the reviewed activation and retention annotation removal with the original
image digest and generation preserved. The measurements are for this sample and do
not establish a fleet-wide latency percentile or universal zero-downtime rollout.

[Rollback check 50745568233](https://github.com/JiRaska/open-bank-oss/actions/runs/50745568233)
then re-scanned the historical seed digest, independently verified its registry mapping
and signature/SBOM/SLSA, and passed the historical pin and high-water contract in dry-run
mode. The writer-token step was skipped, the live pin blob and latest Pyrra pin commit
remained identical. This validates the restoration candidate without replacing live Pods.

The [reviewed exact runtime rescan](https://github.com/JiRaska/open-bank-oss/actions/runs/50745603435)
recorded the new artifact at 06:47:35 UTC (3 minutes 23 seconds after the protected
pin). Both workload identities were covered by the fresh exact scan. The old and new artifacts
were assessed against the same Trivy database. Their advisory sets and package occurrence
counts were unchanged, with zero new and zero disappeared advisories. This sample establishes the
native patch delivery and verification path and its timing. It provides no evidence
of advisory removal for the tested rebuild. Issue closure still requires the separate
exact-scope absence proof in ADR-0408 and ADR-0079.

Pyrra, Presidio analyzer and Presidio anonymizer are the reviewed native runtime families.
The Presidio Deployments are stateless and have multiple replicas, readiness checks and
separate disruption budgets. Their shared TLS Certificate, Services and budgets remain
owned by the original Application. Each dedicated Deployment has its own protected pin,
reviewed same-version build context and monotonic generation. The retained baseline was
seeded through [analyzer run 50809313441](https://github.com/JiRaska/open-bank-oss/actions/runs/50809313441)
and [anonymizer run 50809319669](https://github.com/JiRaska/open-bank-oss/actions/runs/50809319669).
The staged adoption in [PR 20111](https://github.com/JiRaska/open-bank-oss/pull/20111)
was followed by verified unchanged Deployment identities, ready replicas at the exact seed
digests and a successful CA-trusted HTTPS synthetic detection and anonymization check.
This policy enables compatible rebuilds after that evidence. The first direct image refresh,
exact runtime rescan and non-mutating rollback check establish the subsequent rollout proof.
Apicurio and LiteLLM include database dependencies and singleton rollout constraints;
Keycloak includes authentication availability and database dependencies; ingress-nginx
and GlitchTip use Helm/chart or multiple-role deployment structures; the synthetic MCP
harness uses Kustomize. Those components require component-specific review of rendering,
ownership and rollout semantics before they may use this direct lane.

## Alternatives considered

- **Multi-source Application: manifests from `main`, an `images:` overlay from
  `deploy/sandbox`** (this ADR's first draft) — does not render. Argo CD (v3.5 here) builds each
  source on its own, and a kustomize `images:` transformer rewrites only resources inside its own
  kustomization; `ref:` sources feed only Helm `valueFiles`. The overlay would emit nothing and
  the image would stay whatever `main` says.
- **Kustomize remote base pinned to a `main` sha** (`github.com/...//components/<c>?ref=<sha>`
  plus `images:`) — renders, but the repo-server clones the monorepo for every render (a local
  fetch hit kustomize's 27 s timeout), outside Argo's repository credential; a floating `?ref=main`
  would additionally be cached by the overlay's revision, so manifest changes would not sync.
  The verbatim copy has the same semantics (manifests pinned to a `main` sha) without either cost.
- **ArgoCD Image Updater with git write-back** — same topology (pins on a branch), but the
  pinning decision moves into a third-party controller that knows nothing of can-i-deploy,
  `deploy_holds` or our signing; we would re-implement those as its plugins. Rejected: it moves a
  supply-chain control out of code we gate.
- **Exempt deploy PRs from strict up-to-date via a path-scoped ruleset** — conflicts with
  ADR-0042's no-bypass stance, and does not fix the cause: an exempt merge still moves `main` and
  still voids the reserved strict-lane CI.
- **A separate gitops repository** — cleanest isolation, but a second repo's rulesets, signing,
  gates and secrets, and 90 `repoURL` changes, for the same effect as one protected branch.
- **Keep deploy PRs, tune the lanes** (per-kind windows #14238, never closing an armed PR #14346)
  — kept as the interim fix; it makes the PR path reliable but cannot make it fast, because the
  merge still moves `main` (ADR-0343 rejected a disjoint fast lane during a reservation).

## Consequences

**Positive**
- A deploy is build → signed commit → ArgoCD sync: minutes, independent of the merge train,
  the strict lane and any other PR.
- `main` stops receiving dozens of bot commits a day; the merge train and strict lane lose
  their largest source of foreign merges.
- Deploy windows, supersede logic and their gates (`supersede-deploy-prs-ancestry`,
  `deploy-window-decision`) become obsolete and are deleted at the end of migration.

**Negative**
- Gates that read the deploy PR diff on `main` must be re-pointed at pushes to
  `deploy/sandbox`: `deploy-hold-image-pins` (`check-deploy-holds.py`),
  `check-deploy-source-freshness.py`, and `check-deploy-drift.py` (ADR-0236, which compares
  pins on `main` to `version.txt` and must read pins from the deploy branch).
- What is deployed is no longer readable from `main` alone; the admin-ui deployment views and
  any tooling that greps `main` for pins must read `deploy/sandbox`.
- Multi-source Applications are a newer ArgoCD feature; each migrated app must be verified
  synced and healthy before the next.

**Neutral**
- Admission controls are unaffected: Kyverno `verifyImages` and cosign attestations verify the
  image itself, wherever its tag was written.

**Enforcement.** The contract (`check-deploy-pin-branch.py`): a commit touches only `pins/**`;
every pin carries a digest and its kustomization agrees with `pin.json`; `manifests/` equals the
component directory at `manifest_sha` file for file; `manifest_sha` and `image_source_sha` are
ancestors of `main`; neither moves backwards against the previous pin (a rollback may move only
the image); and a service under `deploy_holds` keeps its image. A push to `deploy/sandbox` runs
no workflow (the branch holds none), so the contract is checked by the writer on the candidate
before every write, and by the enforced gate `deploy-pin-branch-contract` against the live tip on
every CI run. The ruleset in
Decision 4 is checked by the existing ruleset-parity tooling (ADR-0254).

### Delivery check

```
git grep -h 'targetRevision:' origin/main -- openbank-infra/gitops/apps | sort | uniq -c
```
Expected after delivery: every Application that pins an image reads `deploy/sandbox`
(`path: pins/<component>`); `main` remains only for Applications without a bot-pinned image. Live:
`kubectl -n argocd get applications -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.spec.source.targetRevision}{"\n"}{end}'`
shows `deploy/sandbox` for each migrated app, and `gh pr list --search "head:chore/gitops-auto-deploy-"`
returns nothing once migration is complete.

## Compliance impact

- PCI DSS: not applicable — no cardholder data path changes; the images deployed are the same.
- DORA: change management for deployments stays signed, attributable and reversible; the audit
  trail moves from PR history on `main` to signed commits on `deploy/sandbox`.
- GDPR: not applicable — no personal data processing changes.
- PSD2: not applicable — no API or SCA behaviour changes.
- CNB: not applicable — no reporting or prudential surface changes.

## References

- ADR-0010 (ArgoCD GitOps), ADR-0042 (branch protection), ADR-0236 (deployed==main drift),
  ADR-0254 (ruleset parity), ADR-0343 (merge train).
- `.github/workflows/auto-deploy.yml`, `.github/workflows/admin-ui-deploy.yml`,
  `openbank-infra/gitops/bootstrap/root-app.yaml`, `openbank-infra/gitops/apps/admin-ui.yaml`.
- Interim fixes: #14238, #14346.
