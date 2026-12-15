# Transaction outbox V2 cutover

See the [service runbook](svc-transaction.md), ADR-0327 and [issue #11652](https://github.com/JiRaska/open-bank-oss/issues/11652).

1. Get approval for the exact artifact and confirm this service's sandbox hold and rollout requirements. Roll out the v1 compatibility artifact to every replica while the original schema is still in use.
2. Set `OPENBANK_OUTBOX_DISPATCH_ENABLED=false` through GitOps. Verify every old dispatcher is disabled and let its active claims complete or expire. Transactional writers continue to enqueue events.
3. Before deploying V29, measure the table while transactional writers remain active:

   ```sql
   SELECT count(*) AS transaction_outbox_rows FROM transaction_outbox;
   ```

   If the result is greater than 1,000,000 rows, do **not** deploy V29 yet. Create both V2 indexes out of band with these exact names and definitions, then wait for both commands to complete:

   ```sql
   CREATE INDEX CONCURRENTLY ix_transaction_outbox_claim
       ON transaction_outbox (created_at, id)
       WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');

   CREATE INDEX CONCURRENTLY ix_transaction_outbox_inflight_aggregate
       ON transaction_outbox (aggregate_id, created_at, id)
       WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');
   ```

   Verify that the query returns exactly two rows and that both are valid before continuing. An invalid index does not satisfy this precondition; resolve or rebuild it concurrently first.

   ```sql
   SELECT c.relname, i.indisvalid
   FROM pg_class c
   JOIN pg_namespace n ON n.oid = c.relnamespace
   JOIN pg_index i ON i.indexrelid = c.oid
   WHERE n.nspname = current_schema()
     AND c.relname IN ('ix_transaction_outbox_claim', 'ix_transaction_outbox_inflight_aggregate')
   ORDER BY c.relname;
   ```

4. Deploy the v2 artifact while dispatch is paused. Flyway adds nullable `next_attempt_at` and `claim_token` to `transaction_outbox` and adds the v2 indexes with plain `CREATE INDEX IF NOT EXISTS`; indexes pre-created above are left in place.
   The Flyway callback gives each V29 lock acquisition five seconds. A lock timeout rolls back
   the migration. Keep dispatch paused and resolve the blocker before retrying. Check the app is
   ready and every API replica uses the v2 artifact.
5. Re-enable dispatch through GitOps. Confirm the backlog drains, delivery continues by aggregate, and the retry and DEAD signals remain healthy.

For rollback, pause dispatch and wait for active claims before restoring the compatible v1 artifact. Retain the added columns, indexes and queued rows. The compatible v1 worker resumes its original retry behavior. Kafka delivery remains at least once, so keep event ID deduplication active throughout.
