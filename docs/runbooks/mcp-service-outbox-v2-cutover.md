# MCP service outbox V2 cutover

See the [service runbook](svc-mcp.md), ADR-0327 and issue #11652. The customer tool-call
fact stream additionally follows ADR-0384 D2 and the producer/consumer pair #18421/#18007.

The dispatch switch is shared by the audit and tool-call relays. The audit pause tracked by
#17766 and the customer fact stream therefore stay disabled throughout schema rollout. A
merged manifest is not rollout evidence: record UTC timestamps and the exact deployed image
IDs for every step.

1. Roll out the compatibility release containing #17717 to every replica while the original
   schema is still in use. Confirm the source revision contains merge commit
   `652622dc019b654c5ce10cccc4f43e87ed61258c`, and record the immutable image digest and
   readiness of every pod. No older pod may remain.
2. Keep `OPENBANK_OUTBOX_DISPATCH_ENABLED=false` through GitOps. Verify the literal value on
   every MCP container, with no `envFrom`, profile, command-line or alternate config source
   that could override it. After the last active dispatch tick, wait at least the two-minute
   claim lease and require zero active claims. Writers may continue to enqueue audit rows.
   A read-only drain probe that exposes no event payload is:

   ```sql
   SELECT now() AS observed_at,
          count(*) FILTER (WHERE status <> 'SENT') AS unsent,
          count(*) FILTER (WHERE status = 'DISPATCHING') AS dispatching,
          count(*) FILTER (
              WHERE status = 'DISPATCHING'
                AND claimed_at >= now() - interval '2 minutes'
          ) AS claims_younger_than_two_minutes,
          max(claimed_at) AS latest_claimed_at
   FROM mcp_audit_outbox;
   ```

3. Deploy the migration artifact while dispatch remains paused. Keep
   `MCP_TOOL_CALL_FACTS_ENABLED=false` so the producer neither persists facts containing raw
   `partyId` nor emits the raw party Kafka key before the consumer and GDPR controls are ready.
   Verify the expected
   Flyway row, nullable V2 columns and indexes, pod readiness and exact image IDs. For #18421,
   V10 creates the separate `mcp_tool_call_outbox`; the audit chain and its rows are unchanged.
4. Activation is a separate reviewed GitOps change, not part of the migration PR. Require both
   the #17766 audit release conditions and the deployed #18007 consumer, pseudonymisation /
   erasure controls and warehouse TTL. Only then restore the intended dispatch setting and
   explicitly opt in with `MCP_TOOL_CALL_FACTS_ENABLED=true`. Verify committed sends, falling
   backlog, consumer progress, healthy retry/DEAD signals and the absence of raw party IDs in
   warehouse records before closing the cutover.

For rollback, set `MCP_TOOL_CALL_FACTS_ENABLED=false`, pause shared dispatch and wait for active
claims to complete or expire before restoring the compatible artifact. Verify all replacement
pods have stopped before any re-enable. Retain additive migrations, indexes, queued rows and all
event history. Kafka delivery remains at least once, so consumers retain event-ID deduplication.

The `outbox-v2-cutover-quiesced` gate proves only the declared state on the migration PR's base.
It does not replace the live rollout, lease-expiry, drain or activation evidence above.
