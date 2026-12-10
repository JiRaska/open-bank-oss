# Transaction V22 sandbox remediation and acceptance — 2026-12-10

Scope: #18547, #13231 and the already-applied V22 in `openbank-sandbox` only. This record does not
release a hold by itself and does not authorize ADR-0355 routing, card backlog re-drive, another
migration, Flyway repair, or database rollback. Merging the reviewed remediation pull request is
the owner decision; a comment or a clean post-check is not.

## Subject and owner

- Environment: `openbank-sandbox`, namespace `payments`, database `openbank_transactions`.
- Maintenance owner: OpenBank transaction maintainers, through review and merge of this record and
  its probe. The conditional operational window must be moved if its prerequisites are not complete
  before its start; this retrospective record does not invent an earlier approved window.
- Migration subject: source commit `a2b1ee4f2f85cc8702492fae128edd7fd7474c9d` contains the
  unchanged reviewed V22 and callback. Candidate worker immutable image digest:
  `sha256:b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae`.
- V22-compatible application rollback subject: original API image digest
  `sha256:4098cd84fd6c5fd39351c9fe6b94d57bb482fcb1e6e3c7a6874cbc655b4305d1`, restored
  through #18542. Any application rollback retains V22, its registry, claims, triggers and financial
  history. Once writers have resumed, both writer and retry barriers must be re-established before
  an application rollback. Temporal worker-routing rollback remains a separate ADR-0355 procedure.

## What happened

Flyway committed V22 at `2026-12-10T08:43:20.912777Z` (87 ms), followed by V23, V25, V26, V27 and
V28. V22 checksum is `-432184293`. Loki places candidate startup and V22 execution in the same boot;
it also places retained legacy worker startup at the same time. The original API pod
`transaction-service-69fd77bcd9-h7xgw` remained present throughout 08:35–08:50 UTC. Therefore the
required old-writer barrier was **not established**. There is no record of the approved retry
inventory, durable retry pause locations, drain observations, controlled resume, or pre-migration
`pg_stat_activity` check. This migration must not be described as barrier-protected.

## Retrospective evidence

The following evidence was read after the event; it bounds the observed exposure but cannot recreate
missing operational records.

- A database aggregate at 13:46:58 UTC found 259 transactions, all initiated before V22. The latest
  initiation was `2026-12-02T22:06:34.938575Z`; there were zero rows initiated during
  08:35–08:50 UTC and no first row after V22. Thus no financial transaction insert is visible in the
  migration window or afterwards up to that observation.
- Prometheus `kube_pod_info` confirms the original API and both newly started workers. Transaction
  API HTTP series in the same interval contain no mutation request. Loki contains 3,839 payments
  entries in 32 streams; the original API's OPA stream contains only health requests. The workers'
  non-health OPA request is their internal authorization check, not a transaction request.
- Primary database counters at 08:35 were 24 inserted, 40 updated and 12 deleted tuples; at 08:44
  they were 1,614 inserted, 244 updated and 12 deleted. The insert increase is consistent with the
  registry/backfill and other migration objects. These database-wide counters are not used as proof
  of an external barrier. The financial-table aggregate above distinguishes that migration activity
  from new transactions.
- Retained Temporal visibility in `openbank-payments` contains only five `PaymentWorkflow`
  executions: four still-running synthetic probes started after 12:58 UTC and the completed isolated
  old-history probe started at 13:27 UTC. There is no retained production payment workflow or
  activity contender around V22.
- Current read-only post-checks found zero duplicate idempotency-key groups, zero transactions
  without claims, zero claims without transactions, and exactly one claim and identity trigger on
  the parent and every attached 2025/2026/2027/2028/default partition.
- The isolated old-history Temporal probe passed on candidate build
  `b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae`. It used recording activities
  only and is evidence of old-history compatibility, not V22 cross-date protection.

No retrospective query can prove the exact set of active/idle-in-transaction sessions immediately
before V22, every external retry's durable state at that instant, or a historical zero-duplicate
report under an active barrier. Those items remain explicitly **not established**. The accepted
residual risk is an unobserved non-Transaction-table side effect or an external retry source not
represented in Loki, Prometheus, retained Temporal visibility, or current reconciliation. The risk
is bounded by the absence of financial rows for eight days before V22 and the deployed mechanism
acceptance below; it is not rewritten as historical compliance.

## Required deployed cross-date acceptance

Run `openbank-transaction-service/deploy/probe_v22_cross_date.py` against the environment. The probe
uses the reviewed V22 bytes only inside a unique temporary schema containing synthetic partitioned
tables. It creates no public transaction, outbox message, Kafka event, Temporal workflow or ledger
journal. Two real PostgreSQL sessions contend on one synthetic idempotency key with different booking
years. Acceptance requires all of the following:

1. the second session is observed blocked by the first uncommitted global claim;
2. after the winner commits, the loser fails with SQLSTATE `23505`;
3. exactly one synthetic transaction and one claim survive;
4. the public transaction count is unchanged and the temporary schema is removed;
5. the JSON evidence records the environment, migration SHA-256, immutable subject and source.

Example invocation (the output must be linked to the remediation pull request before merge):

```bash
python openbank-transaction-service/deploy/probe_v22_cross_date.py \
  --environment openbank-sandbox \
  --subject-digest sha256:b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae \
  --source-commit a2b1ee4f2f85cc8702492fae128edd7fd7474c9d \
  --output .agent-work/v22-cross-date-acceptance.json
```

A failure stops acceptance. Do not weaken the contender, retry against `public`, repair V22, or
remove an unexpected object manually. Investigate the isolated schema and preserve the public
registry and financial history.

**Observed result: PASS.** The probe ran at `2026-12-10T14:01:23.323300Z` and completed at
`2026-12-10T14:01:27.667988Z`. Migration SHA-256 was
`6bbd0b2284aea6bfd7d3a9afdda6bcc16298ea052284342fc514893bb89d6b38`. It observed the required
block, SQLSTATE `23505`, one synthetic row and one claim; `public.transactions` stayed at 259 rows
and schema `v22_acceptance_4cb3140b031545978b7cf100f4cb8726` was removed. The JSON evidence is
linked from the remediation pull request.

## Decision and subsequent controls

With the probe passed and this remediation merged, the environment-specific V22
acceptance is satisfied with the residual risk stated above. It is an acceptance of the already
applied state, not retroactive approval of the missing barriers. Future first-time V22 rollouts must
follow the original runbook in full; an existing V22 row remains a STOP for that procedure.

The #13231/#13888 deployment holds may be released only by a separate reviewed hold-release change
with no image diff. Compatible-v1 rollout, #18437 pause/drain, #15663 outbox-v2 cutover and re-enable
remain separate ordered changes. Card backlog re-drive still needs its own owner approval and hold
conditions. Existing original-API Kafka authorization errors are a separate runtime limitation and
must not be reported as a full runtime PASS.
