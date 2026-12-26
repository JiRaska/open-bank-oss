// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.persistence.outbox

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.security.OpenBaoTransitFieldProtectorIT.Companion.requireDocker
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The plan gate (ADR-0327 D12): the kernel's own D3 claim statement, anti-joins included, against
 * the canonical outbox DDL with a SENT-dominated table, must be served by the partial indexes —
 * **no `Seq Scan` node and `shared hit + read < 500` buffers** — so the finding-5 collapse (Seq
 * Scan + external sort, 163 k buffers, 4–8 s per claim) cannot come back without a red PR in this
 * module's own CI.
 *
 * **What the 500-buffer bound is measured on.** The statement is an `UPDATE … RETURNING`, so its
 * top node is `ModifyTable`, and that node's own buffers are the 25 row writes fanned out over
 * every index on the table (measured 2026-09-30: ~594 buffers for 25 rows with the six indexes a
 * Phase-1 table carries — pk, `event_id`, the OLD `(status, created_at)`, `(aggregate_id)` and the
 * two new partials). That cost scales with `batch × index count`, never with table size, and the
 * old `(status, created_at)` index only leaves in Phase 4. Finding 5 is about the SEARCH — the Seq
 * Scan + sort over the SENT majority — so the buffer bound applies to the claim's search subtree
 * (the child of `ModifyTable`: 209 buffers measured, 83 in the ADR's SELECT-only Appendix B), and
 * the no-Seq-Scan rule applies to the whole statement. Both totals are printed on every run.
 *
 * Two halves, in this order, because a gate that has only ever passed is unfalsified:
 *  1. **Negative** — the same statement against the OLD index shape (`(status, created_at)` +
 *     `(aggregate_id)`, i.e. ledger's V2 + V18 + V24 exactly) must VIOLATE the criteria. If this
 *     stops failing, the criteria have gone vacuous, not the plan good.
 *  2. **Positive** — after applying `db/outbox-v2-template.sql` (the very file a service copies),
 *     the same statement must satisfy them.
 *
 * Plain JDBC on a Testcontainers Postgres: `EXPLAIN` needs no Hibernate, and the statement text
 * uses the repository's projected [OutboxRowSql.claim] renderer with the canonical entity columns.
 * Named parameters are inlined as literals — the only thing a JDBC driver cannot bind. ORM
 * mapping itself is verified by the service integration tests. Docker missing: SKIPPED locally,
 * FAILS when `CI=true`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class OutboxClaimPlanIT {

    private lateinit var pg: GenericContainer<*>
    private lateinit var conn: Connection
    private val mapper = ObjectMapper()
    private val shape = OutboxTableShape("ledger_outbox")
    private val projection =
        "id, event_id, aggregate_id, event_type, payload, status, attempt_count, sent_at, last_error, " +
            "synthetic, created_at, updated_at, claimed_at, next_attempt_at"

    @BeforeAll fun start() {
        requireDocker(DockerClientFactory.instance().isDockerAvailable, System.getenv("CI"))
        pg = GenericContainer(DockerImageName.parse(IMAGE))
            .withEnv("POSTGRES_USER", "ob").withEnv("POSTGRES_PASSWORD", "ob").withEnv("POSTGRES_DB", "ob")
            .withExposedPorts(PG_PORT)
            .waitingFor(Wait.forListeningPort())
        pg.start()
        val url = "jdbc:postgresql://${pg.host}:${pg.getMappedPort(PG_PORT)}/ob"
        // The container reports its port before postgres accepts logins on the first boot; retry briefly.
        var attempt = 0
        while (true) {
            try {
                conn = DriverManager.getConnection(url, "ob", "ob")
                break
            } catch (ex: java.sql.SQLException) {
                if (++attempt > CONNECT_ATTEMPTS) throw ex
                Thread.sleep(CONNECT_BACKOFF_MS)
            }
        }
        conn.autoCommit = true
        conn.createStatement().use { st ->
            // Ledger's V2 + V18 + V24 — the canonical DDL shape before ADR-0327 D2.
            st.execute(
                """
                CREATE TABLE ledger_outbox (
                    id BIGSERIAL PRIMARY KEY,
                    event_id UUID NOT NULL UNIQUE,
                    aggregate_id UUID NOT NULL,
                    event_type VARCHAR(128) NOT NULL,
                    payload TEXT NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    attempt_count INTEGER NOT NULL DEFAULT 0,
                    sent_at TIMESTAMPTZ,
                    last_error TEXT,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
                );
                CREATE INDEX idx_ledger_outbox_status_created_at ON ledger_outbox(status, created_at ASC);
                CREATE INDEX idx_ledger_outbox_aggregate_id ON ledger_outbox(aggregate_id);
                ALTER TABLE ledger_outbox ADD COLUMN claimed_at TIMESTAMPTZ;
                ALTER TABLE ledger_outbox ADD COLUMN synthetic BOOLEAN NOT NULL DEFAULT FALSE;
                """.trimIndent(),
            )
            // ADR-0327 Appendix B seed: a SENT majority and a pending tail, distinct aggregates.
            st.execute(
                """
                INSERT INTO ledger_outbox (event_id, aggregate_id, event_type, payload, status, sent_at, created_at, updated_at)
                SELECT gen_random_uuid(), gen_random_uuid(), 'x', '{}', 'SENT', now(), now() - (g || ' seconds')::interval, now()
                FROM generate_series(1, $SENT_ROWS) g;
                INSERT INTO ledger_outbox (event_id, aggregate_id, event_type, payload, status, created_at, updated_at)
                SELECT gen_random_uuid(), gen_random_uuid(), 'x', '{}', 'PENDING', now(), now() FROM generate_series(1, $PENDING_ROWS);
                """.trimIndent(),
            )
            // The claim's own predicate needs the column even before D2 lands; the OLD shape has it
            // nowhere, which is the point of the negative half — but a missing column is an error,
            // not a plan, so add the column alone and leave the indexes as they were.
            st.execute("ALTER TABLE ledger_outbox ADD COLUMN next_attempt_at TIMESTAMPTZ")
            st.execute("ANALYZE ledger_outbox")
        }
    }

    @AfterAll fun stop() {
        if (::conn.isInitialized) conn.close()
        if (::pg.isInitialized) pg.stop()
    }

    @Test
    @Order(1)
    fun `NEGATIVE - against the old index shape the claim plan violates the gate`() {
        val plan = explainClaim()
        val violations = gateViolations(plan)
        report("old-index-shape", plan, violations)
        assertThat(violations)
            .describedAs(
                "the gate must be able to fail; with the old (status, created_at) index it must. Plan:\n%s",
                plan.toPrettyString(),
            )
            .isNotEmpty()
    }

    @Test
    @Order(2)
    fun `POSITIVE - after the D2 template migration the claim search is index-served under 500 buffers`() {
        val template = checkNotNull(javaClass.getResource("/db/outbox-v2-template.sql")) { "template missing" }
            .readText()
            .replace("<t>", "ledger")
        conn.createStatement().use { st ->
            st.execute(template)
            st.execute("ANALYZE ledger_outbox")
        }
        val plan = explainClaim()
        val violations = gateViolations(plan)
        report("d2-template-shape", plan, violations)
        assertThat(violations)
            .describedAs("claim plan after D2 must be index-served. Plan:\n%s", plan.toPrettyString())
            .isEmpty()
    }

    @Test
    @Order(3)
    fun `the oldest-age read is one probe of the partial index`() {
        val plan = conn.createStatement().use { st ->
            st.executeQuery(
                "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + bind(
                    OutboxSql.oldestProcessable(shape),
                    mapOf("pending" to "PENDING", "failed" to "FAILED", "dispatching" to "DISPATCHING"),
                ),
            ).use { rs ->
                check(rs.next())
                mapper.readTree(rs.getString(1))[0]["Plan"]
            }
        }
        assertThat(nodes(plan).mapNotNull { it["Index Name"]?.asText() }.toList())
            .describedAs(plan.toPrettyString())
            .containsExactly("ix_ledger_outbox_claim")
        val (hit, read) = sharedBuffers(plan)
        assertThat(hit + read).describedAs(plan.toPrettyString()).isLessThan(AGE_BUFFER_LIMIT)
    }

    @Order(4)
    @ParameterizedTest(name = "replacement succeeds: {0}")
    @ValueSource(booleans = [true, false])
    fun `only the replacement claim can acknowledge a reclaimed head`(replacementSucceeds: Boolean) {
        val fenced = OutboxTableShape("fenced_outbox")
        val event = UUID.randomUUID()
        val tail = UUID.randomUUID()
        val aggregate = UUID.randomUUID()
        val oldToken = UUID.randomUUID()
        val newToken = UUID.randomUUID()
        val claimTime = Instant.parse("2026-01-01T00:00:00Z")
        val timeout = Duration.ofSeconds(5)
        val reclaimTime = claimTime.plusSeconds(6)
        seedFencedHead(event, tail, aggregate, claimTime)
        try {
            fun claimAt(now: Instant, token: UUID): List<UUID> = queryColumn(
                OutboxClaimFenceSql.claim(fenced, "$projection, claim_token"),
                mapOf(
                    "pending" to "PENDING",
                    "failed" to "FAILED",
                    "dispatching" to "DISPATCHING",
                    "now" to now,
                    "stale" to now.minus(timeout),
                    "claimToken" to token,
                    "limit" to 2,
                ),
            ) { it.getObject("event_id", UUID::class.java) }

            fun sent(token: UUID): List<UUID> = queryColumn(
                OutboxClaimFenceSql.markSent(fenced, 1),
                mapOf(
                    "sent" to "SENT",
                    "dispatching" to "DISPATCHING",
                    "now" to reclaimTime,
                    "eventId0" to event,
                    "claimToken0" to token,
                ),
            ) { it.getObject("event_id", UUID::class.java) }

            val oldOwner = mapOf("eventId" to event, "dispatching" to "DISPATCHING", "claimToken" to oldToken)
            val newOwner = oldOwner + ("claimToken" to newToken)
            val failure = mapOf(
                "status" to "FAILED",
                "attempts" to 1,
                "error" to "synthetic publish failure",
                "now" to reclaimTime,
                "nextAttemptAt" to reclaimTime.plusSeconds(30),
            )
            fun lockFailure(owner: Map<String, Any>): List<Int> =
                queryColumn(OutboxClaimFenceSql.lockForFailure(fenced), owner) { it.getInt("attempt_count") }
            fun recordFailure(owner: Map<String, Any>): Int = conn.createStatement().use { st ->
                st.executeUpdate(bind(OutboxClaimFenceSql.markFailed(fenced), owner + failure))
            }

            assertThat(claimAt(claimTime, oldToken)).containsExactly(event)
            assertThat(claimAt(claimTime.minusSeconds(1), newToken)).isEmpty()
            assertThat(claimAt(claimTime.plus(timeout), newToken)).isEmpty()
            assertThat(claimAt(reclaimTime, newToken)).containsExactly(event)
            assertThat(sent(oldToken)).isEmpty()
            assertThat(lockFailure(oldOwner)).isEmpty()
            assertThat(recordFailure(oldOwner)).isZero()

            if (replacementSucceeds) {
                assertThat(sent(newToken)).containsExactly(event)
                assertThat(sent(newToken)).isEmpty()
            } else {
                assertThat(lockFailure(newOwner)).containsExactly(0)
                assertThat(recordFailure(newOwner)).isOne()
                assertThat(recordFailure(newOwner)).isZero()
            }
            assertThat(sent(oldToken)).isEmpty()
            assertThat(lockFailure(oldOwner)).isEmpty()
            assertThat(recordFailure(oldOwner)).isZero()
            val row = queryColumn(
                "SELECT status, attempt_count, claim_token FROM fenced_outbox WHERE event_id = :eventId",
                mapOf("eventId" to event),
            ) { Triple(it.getString("status"), it.getInt("attempt_count"), it.getObject("claim_token")) }
            assertThat(row).containsExactly(Triple(if (replacementSucceeds) "SENT" else "FAILED", 1, null))
            assertThat(claimAt(reclaimTime, UUID.randomUUID()))
                .containsExactlyElementsOf(if (replacementSucceeds) listOf(tail) else emptyList())
        } finally {
            conn.createStatement().use { it.execute("DROP TABLE fenced_outbox") }
        }
    }

    private fun seedFencedHead(event: UUID, tail: UUID, aggregate: UUID, claimTime: Instant) {
        conn.createStatement().use { st ->
            st.execute(
                """
                CREATE TEMP TABLE fenced_outbox (LIKE ledger_outbox INCLUDING DEFAULTS);
                ALTER TABLE fenced_outbox ADD COLUMN claim_token UUID;
                INSERT INTO fenced_outbox (event_id, aggregate_id, event_type, payload, status, created_at)
                VALUES ('$event', '$aggregate', 'test', '{}', 'PENDING', '$claimTime'),
                       ('$tail', '$aggregate', 'test', '{}', 'PENDING', '${claimTime.plusSeconds(1)}');
                """.trimIndent(),
            )
        }
    }

    private fun <T> queryColumn(sql: String, params: Map<String, Any>, read: (ResultSet) -> T): List<T> =
        conn.createStatement().use { st ->
            st.executeQuery(bind(sql, params)).use { rs ->
                buildList { while (rs.next()) add(read(rs)) }
            }
        }

    // ── helpers ────────────────────────────────────────────────────────────────

    /** Runs `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)` over [OutboxRowSql.claim] inside a rolled-back transaction. */
    private fun explainClaim(): JsonNode {
        val now = Instant.now()
        val sql = bind(
            OutboxRowSql.claim(shape, projection),
            mapOf(
                "pending" to OutboxStatus.PENDING.name,
                "failed" to OutboxStatus.FAILED.name,
                "dispatching" to OutboxStatus.DISPATCHING.name,
                "now" to now,
                "stale" to now.minus(Duration.ofMinutes(2)),
                "limit" to OutboxDispatch.DEFAULT_BATCH_SIZE,
            ),
        )
        conn.autoCommit = false
        try {
            conn.createStatement().use { st ->
                st.executeQuery("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) $sql").use { rs ->
                    check(rs.next())
                    return mapper.readTree(rs.getString(1))[0]["Plan"]
                }
            }
        } finally {
            conn.rollback()
            conn.autoCommit = true
        }
    }

    /**
     * Inline named parameters as SQL literals for EXPLAIN — the statement text itself is the
     * repository's, unchanged. Longest names first so `:now` never clips `:nowish`-style names.
     */
    private fun bind(sql: String, params: Map<String, Any>): String =
        params.entries.sortedByDescending { it.key.length }.fold(sql) { acc, (name, value) ->
            val literal = when (value) {
                is Number -> value.toString()
                is UUID -> "'$value'::uuid"
                is Instant -> "'$value'::timestamptz"
                else -> "'${value.toString().replace("'", "''")}'"
            }
            acc.replace(Regex(":$name\\b"), literal)
        }

    private fun nodes(plan: JsonNode): Sequence<JsonNode> = sequence {
        yield(plan)
        plan["Plans"]?.forEach { child -> yieldAll(nodes(child)) }
    }

    private fun report(shapeLabel: String, plan: JsonNode, violations: List<String>) {
        val (hit, read) = sharedBuffers(plan)
        val (sHit, sRead) = sharedBuffers(searchSubtree(plan))
        println(
            "outbox-claim-plan[$shapeLabel]: statement shared hit+read=${hit + read} " +
                "(search subtree ${sHit + sRead}, " +
                "row writes ${hit + read - sHit - sRead}) seqscan=${hasSeqScan(plan)} " +
                "gate(no Seq Scan anywhere; search subtree < $BUFFER_LIMIT) -> ${if (violations.isEmpty()) "PASS" else violations}",
        )
    }

    /** The claim's search: the child of the top `ModifyTable` node (the statement itself when there is none). */
    private fun searchSubtree(plan: JsonNode): JsonNode =
        if (plan["Node Type"]?.asText() == "ModifyTable") plan["Plans"]?.firstOrNull() ?: plan else plan

    private fun hasSeqScan(plan: JsonNode): Boolean = nodes(plan).any { it["Node Type"]?.asText() == "Seq Scan" }

    /** Top-node buffer totals include every child (Postgres accumulates them upward). */
    private fun sharedBuffers(plan: JsonNode): Pair<Long, Long> =
        (plan["Shared Hit Blocks"]?.asLong() ?: 0L) to (plan["Shared Read Blocks"]?.asLong() ?: 0L)

    private fun gateViolations(plan: JsonNode): List<String> {
        val out = mutableListOf<String>()
        if (hasSeqScan(plan)) out += "plan contains a Seq Scan node"
        val (hit, read) = sharedBuffers(searchSubtree(plan))
        if (hit + read >= BUFFER_LIMIT) out += "claim search shared buffers hit+read = ${hit + read} >= $BUFFER_LIMIT"
        return out
    }

    private companion object {
        const val IMAGE = "postgres:18.6-alpine" // the fleet's PostgresBase image (openbank-libs-testing)
        const val PG_PORT = 5432
        const val SENT_ROWS = 200_000
        const val PENDING_ROWS = 50_000
        const val BUFFER_LIMIT = 500L
        const val AGE_BUFFER_LIMIT = 10L
        const val CONNECT_ATTEMPTS = 30
        const val CONNECT_BACKOFF_MS = 500L
    }
}
