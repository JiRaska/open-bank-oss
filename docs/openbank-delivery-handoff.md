# OpenBank delivery handoff

This draft transfers ten workstreams to the next implementation agent. It records
a checkpoint against live `main` `bc8ad36355fb9a90289ac2e180bd4388b41acb02`, not a
release or approval. Keep the ten acceptance conditions intact. Recheck the
current PR head, required checks, independent reviews and deployed digest before
relying on any result below. Treat isolated, hosted CI and deployed evidence as
distinct scopes.

The 17 December text is obsolete. Of the 33 pull requests it cited, 32 are merged
and only draft [#19174](https://github.com/JiRaska/open-bank-oss/pull/19174)
remains open. Owner-export selection landed in
[#19205](https://github.com/JiRaska/open-bank-oss/pull/19205). The
`owner-export-postgres-fixtures` gate is enforced. Priority 8 providers
[#18800](https://github.com/JiRaska/open-bank-oss/pull/18800) and
[#18797](https://github.com/JiRaska/open-bank-oss/pull/18797) are merged. Merged
code is not deployed acceptance.

## Start here

1. Read [`AGENTS.md`](../AGENTS.md), [`CONTRIBUTING.md`](../CONTRIBUTING.md) and
   [`openbank-libs/governance/rules.yaml`](../openbank-libs/governance/rules.yaml).
   Preserve the existing primary checkout and use separate worktrees. Sign
   commits and stage explicit files. Keep independent review on every change.
   Money-path PRs require one authorized human approval or, for the owner's own PR
   where permitted, an explicit owner decision on the exact head SHA.
   Do not mark a draft ready, arm, merge or bypass review or merge rules.
2. Recheck live `main`, this pull request and the open queue before starting
   work. Drafts wait for the author. Recheck live workflow runs before any
   replacement or rerun. Use `devmem ci <run-id>` before investigating a failed
   run. If memory is unreachable, use the failure-recall integration with a
   sanitized excerpt.
3. Treat owner-export selection as landed. `scripts/statements/owner-export/owners.json`
   is the ownership source read by `.github/scripts/owner-export-ownership.py`.
   Unknown paths, symlink replacements, mixed inputs and missing owners still
   select the full fleet. The PostgreSQL fixtures run in the enforced
   `owner-export-postgres-fixtures` gate on every pull request. Do not reopen
   selector implementation work unless live `main` has regressed.
4. Continue remaining acceptance from the live queue that maps to these
   priorities:
   - [#19174](https://github.com/JiRaska/open-bank-oss/pull/19174) is the only
     originally cited pull request still open. Recheck its live head. After the
     merge from current `main`, the remaining unique diff is the local ClamAV
     test fixture. Scanner manifests and non-root startup already landed in
     [#19041](https://github.com/JiRaska/open-bank-oss/pull/19041) and
     [#19578](https://github.com/JiRaska/open-bank-oss/pull/19578).
   - [#19064](https://github.com/JiRaska/open-bank-oss/pull/19064) is an open
     draft for first product-shadow divergence detection. Recheck its live head,
     required checks and independent review before any further step.
   - [#19101](https://github.com/JiRaska/open-bank-oss/pull/19101) is an open
     money-path Ledger draft. It still needs the applicable money-path PR decision.
   Use approved identities and normal service routes for deployed verification.
   For each acceptance, record the exact revision or digest, observation scope,
   result, negative control and the applicable independent approval.

## Landed since the 17 December checkpoint

- Owner-export path attribution and the enforced PostgreSQL fixture gate landed
  in [#19205](https://github.com/JiRaska/open-bank-oss/pull/19205).
- Period-close, historical export and Ledger isolation work cited above is on
  `main`, including
  [#19125](https://github.com/JiRaska/open-bank-oss/pull/19125),
  [#19175](https://github.com/JiRaska/open-bank-oss/pull/19175),
  [#19179](https://github.com/JiRaska/open-bank-oss/pull/19179) and
  [#19203](https://github.com/JiRaska/open-bank-oss/pull/19203). Isolated
  scheduled-close coverage landed in
  [#19098](https://github.com/JiRaska/open-bank-oss/pull/19098).
- Durable domestic-payment approval landed in
  [#19054](https://github.com/JiRaska/open-bank-oss/pull/19054).
- SCA step-up and hosted CI transport cases landed in
  [#19057](https://github.com/JiRaska/open-bank-oss/pull/19057),
  [#19082](https://github.com/JiRaska/open-bank-oss/pull/19082),
  [#19156](https://github.com/JiRaska/open-bank-oss/pull/19156) and
  [#19167](https://github.com/JiRaska/open-bank-oss/pull/19167).
- Customer Edge audience checks and the sandbox transfer audience mapper landed
  in [#19151](https://github.com/JiRaska/open-bank-oss/pull/19151) and
  [#19121](https://github.com/JiRaska/open-bank-oss/pull/19121).
- Protected-account provider and customer read landed in
  [#18800](https://github.com/JiRaska/open-bank-oss/pull/18800) and
  [#18797](https://github.com/JiRaska/open-bank-oss/pull/18797), with catalog
  pinning in [#19276](https://github.com/JiRaska/open-bank-oss/pull/19276).
- Party malware scanning landed in
  [#19041](https://github.com/JiRaska/open-bank-oss/pull/19041). Non-root ClamAV
  startup landed in
  [#19578](https://github.com/JiRaska/open-bank-oss/pull/19578).
- Lending decline-review code, Customer Edge request path and staff queue landed
  in [#19058](https://github.com/JiRaska/open-bank-oss/pull/19058),
  [#19060](https://github.com/JiRaska/open-bank-oss/pull/19060),
  [#19152](https://github.com/JiRaska/open-bank-oss/pull/19152) and
  [#19338](https://github.com/JiRaska/open-bank-oss/pull/19338).

## Ten acceptance conditions

| Priority | Evidence on live main | First action and completion condition |
| --- | --- | --- |
| 1. Period close and reconciliation | Statement scheduling, historical owner exports and Ledger test isolation are on `main`. Isolated scheduled-close coverage exists. [#17825](https://github.com/JiRaska/open-bank-oss/issues/17825), [#17802](https://github.com/JiRaska/open-bank-oss/issues/17802) and [#13167](https://github.com/JiRaska/open-bank-oss/issues/13167) remain open. | Observe a genuine scheduled close on the approved deployed build and verify its period and per-pocket results. Complete [#17825](https://github.com/JiRaska/open-bank-oss/issues/17825) using approved source and archive evidence, reconcile the approved historical set and retain repair receipts. Isolated test close is not that observation. |
| 2. Durable payments and approvals | [#19054](https://github.com/JiRaska/open-bank-oss/pull/19054) is merged. [#19318](https://github.com/JiRaska/open-bank-oss/issues/19318) remains open for scheduled approval reconciliation. | Obtain one authorized human PR decision for any remaining payment change, use an approved publication and rollout path, and verify durable behavior across restart, retry and cutover with one posting and one approval execution. |
| 3. Runtime four-eyes and trustworthy CI | Maker/checker and hosted CI transport pull requests cited on 17 December are merged. | Verify actual maker rejection and distinct checker success on the deployed approved build. Exercise the normal external-fork path and demonstrate reliable CI during the image-source failure case. |
| 4. OIDC audience | Audience mapper and Customer Edge JWT audience tests are on `main`. | Obtain an approved synthetic pair for the same identity and client with audience as the meaningful difference. Run the pair through the normal deployed read route and correlate the policy call. |
| 5. Sandbox digest and canary rollback | Preflight hardening is on `main`. [#16630](https://github.com/JiRaska/open-bank-oss/issues/16630) remains open: money-path canary pods still lack the traffic needed for analysis to gate. | Resolve [#16630](https://github.com/JiRaska/open-bank-oss/issues/16630) with an approved capacity and traffic plan. Verify the running digest and distinct stable and canary backends, capture real finite analysis samples and prove abort and stable recovery under the normal controller. |
| 6. Signed Product IR and shadow evidence | Catalog, Interest and Account IR work cited on 17 December is on `main`, including later v2 key support. [#19025](https://github.com/JiRaska/open-bank-oss/issues/19025) remains open. Draft [#19064](https://github.com/JiRaska/open-bank-oss/pull/19064) covers first-divergence detection. | Recheck [#19064](https://github.com/JiRaska/open-bank-oss/pull/19064) against live checks and review. Verify the approved deployed client entitlement and scheduled catalog ingestion. Capture a verified signed revision through actual Interest and Billing shadow application, including applied revision, effect and failure or recovery evidence. Scheduler liveness alone does not establish application. |
| 7. Scheduled controls, isolated benchmark and restore | Isolated recovery, receipt and soak-fixture pull requests cited on 17 December are merged. [#8347](https://github.com/JiRaska/open-bank-oss/issues/8347) remains open. The latest scheduled `dr-restore-verify` run recorded here is the 2026-10-14 failure. | Recheck the live DR workflow. Capture the official scheduled run, exact runtime image, restore watermark, reconciliation and cleanup. Obtain the approved ADR-0356 capacity profile and use the isolated full-scale workload with its fault, cost and recovery criteria. Three arrivals give functional evidence only. |
| 8. Protected account from frontline to customer | [#18800](https://github.com/JiRaska/open-bank-oss/pull/18800) and [#18797](https://github.com/JiRaska/open-bank-oss/pull/18797) are merged, with catalog pinning in [#19276](https://github.com/JiRaska/open-bank-oss/pull/19276). | Align the approved client contract with the landed reads. Verify the ordinary frontline-to-customer workflow on the deployed approved build, including pending, active and unauthorized cases from the customer interface. |
| 9. Safe document intake | Party scanning and non-root ClamAV startup are on `main`. [#19114](https://github.com/JiRaska/open-bank-oss/issues/19114) remains open. Draft [#19174](https://github.com/JiRaska/open-bank-oss/pull/19174) now uniquely changes the local test signature fixture after the merge from current `main`. | Recheck [#19174](https://github.com/JiRaska/open-bank-oss/pull/19174) against live `main` and keep it draft until the author and independent review say otherwise. Complete [#19114](https://github.com/JiRaska/open-bank-oss/issues/19114) with approved scanner-image and signature-database provenance, supported bootstrap and freshness, clean acceptance, malicious rejection and unavailable-scanner fail-closed behavior on the approved deployed route. |
| 10. Lending with human review | Decline-review request, staff decision and admin queue code are on `main`. The customer app must not offer the review until [#19273](https://github.com/JiRaska/open-bank-oss/issues/19273). [#15723](https://github.com/JiRaska/open-bank-oss/issues/15723) remains open for screening gaps. | Resolve the source of authority and expiry/revocation semantics for application-bound KYC and sanctions checks. Verify the normal workflow with a distinct authenticated human checker and a single atomic offer. Rejection, stale evidence, cross-application replay and failed commit must produce no offer. |

All ten priorities remain open at this checkpoint. The references above are entry
points for rerunning or extending the evidence. Keep private operational material
and local receipts in the authorized workspace.
