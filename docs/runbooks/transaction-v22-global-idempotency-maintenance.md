# Transaction V22 global-idempotency maintenance

Scope: issue #13231 and migration `V22__global_transaction_idempotency.sql` only.
This is a preparation and verification procedure, not evidence that any environment has executed it.
The transaction deploy holds remain unchanged. ADR-0355 / #13888 worker rollout and routing rollback
are independent and are not authorized by this runbook.

V22 locks `transactions` and every attached partition, checks all historical keys, creates and
backfills the global registry, and installs its triggers in one PostgreSQL transaction. A registered
`BEFORE_EACH_MIGRATE` Flyway callback targets only V22 and sets `SET LOCAL lock_timeout = '5s'` in
the same migration transaction. It bounds lock acquisition; it does not bound the scan/backfill after
the lock is acquired. A timeout aborts the whole migration. Never run the SQL outside Flyway, in
multiple sessions, or with a nontransactional wrapper.

## 1. Approve and identify the subject

Before changing an environment, record:

- the maintenance owner, exact immutable target image digest, source commit, environment and window;
- confirmation that the target contains the reviewed V22 file, its registered callback and its test;
- the previous **V22-compatible** application image selected for application rollback;
- the approved writer/retry inventory and the people authorized to pause and resume each source;
- a restorable database backup and the environment's normal money-path approval record.

Do not infer any of these from a merged PR, a green local test, or a closed issue.

From a read-only migration session, require both of these checks before proceeding:

```sql
-- Expect no V22 row for a first-time rollout. If a row exists, STOP: do not edit or rerun it.
SELECT installed_rank, version, script, checksum, success
FROM flyway_schema_history
WHERE version = '22';

-- Expect NULL before first-time rollout. Any existing object requires investigation.
SELECT to_regclass('public.transaction_idempotency_keys');
```

A historical V22 checksum from another build is a stop condition, not a reason for Flyway `repair`.
The callback deliberately leaves the committed V22 bytes unchanged, preserving forward-only Flyway
history. It can bound only a pending V22; an already applied V22 must never be rewritten or rerun.

## 2. Establish the writer and retry barrier

The ADR-0355 `worker_preparation` phase is independent of this migration. It may introduce only
the retained legacy and candidate Temporal worker Deployments while both holds and the original
mixed API/worker Rollout remain unchanged. It does not execute V22 or establish either barrier.
After deployed Temporal compatibility evidence is accepted, use the following separately reviewed
V22 environment configuration before the hold release and candidate API rollout. If any prerequisite
is incomplete at the start of the conditional window, record the reason and move the window; do not
turn preparation evidence into permission to deploy the API or run Flyway.

Use separately reviewed environment configuration; do not make ad-hoc GitOps or workload edits.
The barrier has two independent halves and both must remain active until the post-checks finish:

1. **Writers.** Stop new transaction mutations at the approved ingress/control plane and drain
   in-flight requests for at least the configured maximum request duration. Stop old transaction
   API/database writers and payment workers through the approved environment change. Verify that no
   old writer replica remains. Scaling a pod down is not, by itself, proof that upstream writes have
   stopped.
2. **Retries.** Pause every source that can retry initiation or another transaction write, including
   scheme adapters, standing orders, interest/billing producers, card ledger-posting re-drive,
   workflow activities and direct maintenance jobs. Preserve durable attempts with their original
   idempotency keys; do not discard, regenerate or resubmit them under new keys. Record where each
   retry is paused and how it will be resumed without an unbounded burst.

Derive the inventory from the deployed environment, not only from repository dependencies. For every
entry record source, namespace, barrier mechanism, drain observation, retry-storage location,
operator and UTC timestamp. An inventory item without that record is **unverified**.

Immediately before migration, inspect database activity from the migration session:

```sql
SELECT pid, usename, application_name, client_addr, state,
       wait_event_type, wait_event,
       now() - xact_start AS transaction_age,
       left(query, 160) AS query
FROM pg_stat_activity
WHERE datname = current_database()
  AND pid <> pg_backend_pid()
  AND (state = 'active' OR state = 'idle in transaction')
ORDER BY xact_start;
```

Require no unexpected writer/retry session. This query is only a point-in-time check; the external
barrier is what prevents a new writer after the query. Keep the migration session available and do
not open traffic while investigating an unexpected row.

## 3. Reconcile duplicate keys before migration

Run and retain this report while the barrier is active:

```sql
SELECT idempotency_key,
       count(*) AS transaction_count,
       jsonb_agg(
         jsonb_build_object(
           'transaction_id', id,
           'booking_date', booking_date,
           'status', status,
           'initiated_at', initiated_at
         ) ORDER BY booking_date, id
       ) AS transactions
FROM transactions
GROUP BY idempotency_key
HAVING count(*) > 1
ORDER BY idempotency_key;
```

- **Zero rows:** retain the timestamped empty result as the duplicate-key precheck.
- **Any row:** STOP before migration. V22 would also abort on this condition. Keep writers and
  retries quiesced and preserve every financial row.

For each duplicate group, the reconciliation owner must compare the source command/retry history,
transaction status, outbox/workflow facts and ledger journals. The accepted plan must identify the
authoritative transaction, every duplicate, the ledger/customer impact and any compensating action.
There is no automatic winner: do not select the earliest/latest row, delete history, release a key,
or mark a non-`COMPLETED` replay as booked. Apply any remediation through a separately reviewed
money-path change, then rerun the report and require zero rows before attempting V22.

## 4. Execute with a bounded lock wait

Deploy only the approved subject through the normal Flyway path while both barriers remain active.
Before V22, its registered callback executes `SET LOCAL lock_timeout = '5s'`; `canHandleInTransaction`
keeps the callback and migration in one transaction, including the recursive `ACCESS EXCLUSIVE` lock.
The migration either commits the registry, backfill and both triggers together or rolls all of them back.

The reproducible repository check uses real PostgreSQL lock contention, real Flyway V22 execution and
the production callback:

```bash
./gradlew :openbank-transaction-service:test \
  --tests 'com.openbank.transaction.integration.TransactionGlobalIdempotencyIT'
```

The lock test migrates an isolated schema to V21, holds `ACCESS SHARE` on its partitioned
`transactions` table, then runs V22 through Flyway. It requires SQLSTATE `55P03` within the configured
bound, checks that no registry survives the rollback, then reruns Flyway successfully after releasing
the blocker. It also verifies the production callback registration. The same class proves historical
duplicate abort, cross-date contenders, replay status, trigger inheritance and fail-closed pointers.
This is repository evidence, not proof of a deployed image or environment barrier.

If deployment reports SQLSTATE `55P03` / `lock timeout`:

1. treat the migration as not applied and keep both barriers active;
2. identify and drain the blocker rather than killing an uncertain financial transaction;
3. confirm V22 did not commit using the preflight queries;
4. retry the approved deployment only after the blocker is gone and the owner accepts the new attempt.

Do not use Flyway `repair`, disable the timeout, drop a lock, or open writes to let the migration
finish. A failed V22 leaves old cross-date writers unprotected.

## 5. Verify before resuming writers or retries

Require a successful V22 Flyway row whose checksum matches the approved artifact, then run:

```sql
-- Both directions must return zero immediately after the barrier-protected backfill.
SELECT count(*) AS transactions_without_claim
FROM transactions t
LEFT JOIN transaction_idempotency_keys r
  ON r.idempotency_key = t.idempotency_key
 AND r.transaction_id = t.id
 AND r.booking_date = t.booking_date
WHERE r.idempotency_key IS NULL;

SELECT count(*) AS claims_without_transaction
FROM transaction_idempotency_keys r
LEFT JOIN transactions t
  ON t.idempotency_key = r.idempotency_key
 AND t.id = r.transaction_id
 AND t.booking_date = r.booking_date
WHERE t.id IS NULL;

-- The parent and each attached partition must expose both named triggers.
SELECT c.relname,
       count(*) FILTER (WHERE t.tgname = 'claim_transaction_idempotency_key') AS claim_triggers,
       count(*) FILTER (WHERE t.tgname = 'guard_transaction_idempotency_identity') AS identity_triggers
FROM pg_class c
JOIN pg_namespace n ON n.oid = c.relnamespace
LEFT JOIN pg_trigger t
  ON t.tgrelid = c.oid
 AND t.tgname IN ('claim_transaction_idempotency_key', 'guard_transaction_idempotency_identity')
WHERE n.nspname = current_schema()
  AND (
    c.oid = 'transactions'::regclass
    OR c.oid IN (
      SELECT inhrelid FROM pg_inherits WHERE inhparent = 'transactions'::regclass
    )
  )
GROUP BY c.relname
ORDER BY c.relname;
```

Every `transactions` parent/partition row must have exactly one of each trigger. Then rerun the
duplicate report and require zero rows. Any missing/orphan pointer or trigger is a failed
verification: keep the barrier closed and do not repair it by inventing a claim.

Start the approved V22-compatible application with retries still paused and verify health plus the
read-only checks above. Environment acceptance still needs the approved deployed cross-date probe or
equivalent environment-specific evidence; do not substitute a CI result for that observation. Resume
durable retry sources in a controlled order with their original keys, remove the ingress barrier last,
and observe for duplicates, reconciliation findings and retry bursts. Card backlog re-drive requires
its own owner approval and the separate card-processing hold conditions.

## 6. Rollback and failed-window handling

**Before V22 commits:** keep the old application and both barriers in place. A duplicate-key or lock
failure rolls back the migration; it does not make continued old writers safe. Reconcile or remove
the blocker and obtain approval for another attempt, or close the window without resuming until the
owner accepts that decision.

**After V22 commits but before writer resume:** application rollback means restoring the separately
approved V22-compatible application image while retaining V22, its registry and triggers. Verify the
same invariants before opening traffic. Do not assume an arbitrary old image or a Temporal SDK
downgrade is compatible; ADR-0355 worker-routing rollback is a separate procedure.

**After writers resume:** re-establish both barriers before any application rollback. Retain the
registry, claims, triggers and all financial history. Never drop the registry, disable triggers,
release keys or delete rows as rollback. Removing protection is a new, separately approved
maintenance operation with every writer and retry source quiesced.

A rollback does not authorize card backlog re-drive, hold release, a new target image or live worker
changes. Record which branch was taken, all verification output and the owner's decision.

## Environment evidence record — complete externally

No row below is completed by this repository change.

| Condition | Required environment evidence | Record |
|---|---|---|
| Subject and window | Owner, immutable digest/source, environment, UTC window | PENDING |
| Writer barrier | Inventory, drain output, zero old writers, barrier verification | PENDING |
| Retry barrier | Paused sources, durable retry locations, bounded resume plan | PENDING |
| Duplicate reconciliation | Empty report or accepted per-key remediation plus empty rerun | PENDING |
| Bounded lock wait | Approved V22+callback artifact; deployed result or accepted timeout handling | PENDING |
| Rollback plans | Compatible application subject and branch-specific approvals | PENDING |
| Post-checks | Flyway checksum, registry/trigger/duplicate results, deployed probe | PENDING |
| Governance decision | Separate owner review; holds remain unless explicitly changed | PENDING |

## 7. Already-applied V22 remediation

An existing V22 row is a STOP for the first-time procedure above, not a reason to claim that its
barriers existed retrospectively. Do not repair, rerun, rewrite or roll back the migration. The owner
must review an environment-specific record that identifies the subject and rollback image, separates
retrospective evidence from unavailable barrier records, states residual risk, and requires the
current registry/trigger/reconciliation checks plus a deployed cross-date probe or equivalent
environment-specific evidence. The probe must isolate synthetic writes and must not create financial
transactions, outbox events or workflows.

The reviewed `transaction-v22-sandbox-acceptance-20261210.md` record and its isolated PostgreSQL
contender probe are the implementation of this path for #18547. Such acceptance does not release a
hold by itself: hold release remains a separate reviewed change, and future first-time deployments
must establish both barriers before application boot can run Flyway.
