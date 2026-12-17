# OpenBank delivery handoff

This draft transfers ten workstreams to the next implementation agent. It records
a checkpoint, not a release or approval. Keep the ten acceptance conditions intact.
Recheck the current PR head, required checks, independent reviews and deployed
digest before relying on any result below. Treat isolated, hosted CI and deployed
evidence as distinct scopes.

## Start here

1. Read the repository instructions and governance rules. Preserve the existing
   primary checkout and use separate worktrees. Sign commits and stage explicit
   files. Respect the independent review gates, including two approvals for
   money-path work.
2. Check [Ledger export CI](https://github.com/JiRaska/open-bank-oss/actions/runs/50137312633),
   [Ledger test isolation CI](https://github.com/JiRaska/open-bank-oss/actions/runs/50146368182),
   [Interest CI](https://github.com/JiRaska/open-bank-oss/actions/runs/50142424385)
   and [Party CI](https://github.com/JiRaska/open-bank-oss/actions/runs/50133099239).
   Use `devmem ci <run-id>` before investigating a failed run. If memory is
   unreachable, use the failure-recall integration with a sanitized excerpt.
   Recheck the live run before starting a replacement or rerun.
3. Continue the owner-export CI selector with one exact source of path ownership.
   Verify PR and main selection, required producer and consumer modules, existing
   dependency expansion, and full-fleet fallback for unknown paths, symlinks,
   mixed inputs and missing owners. Run the PostgreSQL export fixtures separately.
4. Advance independently reviewable PRs in dependency order. Use approved
   identities and normal service routes for deployed verification. For each
   acceptance, record the exact revision or digest, observation scope, result,
   negative control and the applicable independent approval.

## Verification since the initial handoff

- The local owner-export selector candidate passed 94 repository-root push/PR
  scenarios and 53 shell self-test scenarios. The combined #19179/#19175 paths
  select Ledger, Statement, Billing, Interest and Simulation. The observed prior
  selection was 64 modules. Unknown paths, symlink replacements and missing
  owners preserve the full-fleet fallback. The candidate is in the local
  `codex/ci-owner-export-selector` worktree. The SQL fixtures remain opt-in.
- [Interest service job](https://github.com/JiRaska/open-bank-oss/actions/runs/50142424385/job/154622494726)
  completed on `85753c121d` with 304 tests passing and zero skips. The full
  Services workflow passed. Review and deployed catalog access remain separate
  acceptance steps.
- [Ledger repair job](https://github.com/JiRaska/open-bank-oss/actions/runs/50146368182/job/154641191059)
  passed on `317d67e765`. The hosted JUnit report contains 798 passing tests
  and six skips. The manual waiver case and 15 scheduler cases all ran and
  passed. The original owner-export workflow is separate. Consult its live
  state before deciding whether to retry its Ledger job.

## Ten acceptance conditions

| Priority | Evidence at handoff | First action and completion condition |
| --- | --- | --- |
| 1. Period close and reconciliation | Statement scheduling and dry-run hardening in [#19125](https://github.com/JiRaska/open-bank-oss/pull/19125), [#19144](https://github.com/JiRaska/open-bank-oss/pull/19144) and [#19155](https://github.com/JiRaska/open-bank-oss/pull/19155). Exact owner exports in [#19175](https://github.com/JiRaska/open-bank-oss/pull/19175) and [#19179](https://github.com/JiRaska/open-bank-oss/pull/19179) exercised against isolated PostgreSQL. [#19203](https://github.com/JiRaska/open-bank-oss/pull/19203) isolates a test race, with 16 local tests passing. | Resolve the outstanding CI and reviews. Observe a genuine scheduled close and verify its period and per-pocket results. Complete [#17825](https://github.com/JiRaska/open-bank-oss/issues/17825) using approved source and archive evidence, reconcile the approved historical set and retain repair receipts. |
| 2. Durable payments and approvals | [#19054](https://github.com/JiRaska/open-bank-oss/pull/19054) has hosted tests for concurrent claims, one payment and one outbox, modified replay rejection and persistence independent of Redis. Isolated promotion and OCI packaging evidence exist. | Obtain independent money-path approvals, use an approved publication and rollout path, and verify durable behavior across restart, retry and cutover with one posting and one approval execution. |
| 3. Runtime four-eyes and trustworthy CI | [#19057](https://github.com/JiRaska/open-bank-oss/pull/19057) has hosted maker/checker binding and one-write tests. [#19082](https://github.com/JiRaska/open-bank-oss/pull/19082), [#19156](https://github.com/JiRaska/open-bank-oss/pull/19156) and [#19167](https://github.com/JiRaska/open-bank-oss/pull/19167) cover CI transport and runner cases. | Verify actual maker rejection and distinct checker success on the deployed approved build. Exercise the normal external-fork path and demonstrate reliable CI during the image-source failure case. |
| 4. OIDC audience | [#19113](https://github.com/JiRaska/open-bank-oss/pull/19113) pins Customer Edge. Isolated ES256 accepts the intended audience and rejects a different one. [#19151](https://github.com/JiRaska/open-bank-oss/pull/19151) covers the authorization boundary including valid audience with policy denial. | Obtain an approved synthetic pair for the same identity and client with audience as the meaningful difference. Run the pair through the normal deployed read route and correlate the policy call. [#19121](https://github.com/JiRaska/open-bank-oss/pull/19121) prepares the positive case. |
| 5. Sandbox digest and canary rollback | [#19067](https://github.com/JiRaska/open-bank-oss/pull/19067) makes preflight stricter. Actual rollback was demonstrated in isolation. | Resolve [#16630](https://github.com/JiRaska/open-bank-oss/issues/16630) with an approved capacity and traffic plan. Verify the running digest and distinct stable and canary backends, capture real finite analysis samples and prove abort and stable recovery under the normal controller. |
| 6. Signed Product IR and shadow evidence | Catalog support in [#19139](https://github.com/JiRaska/open-bank-oss/pull/19139). Drift checks and runtime attribution in [#19164](https://github.com/JiRaska/open-bank-oss/pull/19164), [#19153](https://github.com/JiRaska/open-bank-oss/pull/19153) and [#19181](https://github.com/JiRaska/open-bank-oss/pull/19181). Signed shadow effects exercised locally. | Verify the approved deployed client entitlement and scheduled catalog ingestion. Capture a verified signed revision through actual Interest and Billing shadow application, including applied revision, effect and failure or recovery evidence. Scheduler liveness alone does not establish application. |
| 7. Scheduled controls, isolated benchmark and restore | [#19065](https://github.com/JiRaska/open-bank-oss/pull/19065) exercised owned PITR and a real Ledger read. [#19074](https://github.com/JiRaska/open-bank-oss/pull/19074) and [#19192](https://github.com/JiRaska/open-bank-oss/pull/19192) strengthen receipts. [#19088](https://github.com/JiRaska/open-bank-oss/pull/19088) precedes [#19168](https://github.com/JiRaska/open-bank-oss/pull/19168). Three normal isolated bookings produced balanced journals and zero residual reserves. | Capture the official scheduled run, exact runtime image, restore watermark, reconciliation and cleanup. Obtain the approved ADR-0356 capacity profile and use the isolated full-scale workload with its fault, cost and recovery criteria. Three arrivals give functional evidence only. |
| 8. Protected account from frontline to customer | Account provider [#18800](https://github.com/JiRaska/open-bank-oss/pull/18800) was green, including frontline and migration coverage. Customer Edge consumer [#18797](https://github.com/JiRaska/open-bank-oss/pull/18797) depends on the provider. | Land the provider after independent review, refresh the consumer against main, then align the approved client contract. Verify the ordinary frontline-to-customer workflow, including pending, active and unauthorized cases from the customer interface. |
| 9. Safe document intake | [#19041](https://github.com/JiRaska/open-bank-oss/pull/19041) covers intake controls. [#19174](https://github.com/JiRaska/open-bank-oss/pull/19174) ran three real Party HTTP cases against isolated rootless ClamAV with synthetic signatures. | Resolve approved scanner-image and signature-database provenance through [#19114](https://github.com/JiRaska/open-bank-oss/issues/19114). Demonstrate supported bootstrap and freshness, clean acceptance, malicious rejection and unavailable-scanner fail-closed behavior on the approved deployed route. |
| 10. Lending with human review | [#19058](https://github.com/JiRaska/open-bank-oss/pull/19058), [#19060](https://github.com/JiRaska/open-bank-oss/pull/19060) and [#19152](https://github.com/JiRaska/open-bank-oss/pull/19152) cover review and atomic transition. [#19165](https://github.com/JiRaska/open-bank-oss/pull/19165) and [#19169](https://github.com/JiRaska/open-bank-oss/pull/19169) improve supplier and KYC provenance. | Resolve the source of authority and expiry/revocation semantics for application-bound KYC and sanctions checks. Verify the normal workflow with a distinct authenticated human checker and a single atomic offer. Rejection, stale evidence, cross-application replay and failed commit must produce no offer. |

All ten priorities remain open at this checkpoint. The references above are entry
points for rerunning or extending the evidence. Keep private operational material
and local receipts in the authorized workspace.
