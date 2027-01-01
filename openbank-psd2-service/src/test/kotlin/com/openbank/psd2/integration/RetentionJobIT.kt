// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.psd2.infrastructure.persistence.PgRetention
import com.openbank.psd2.infrastructure.persistence.RetainedRecord
import com.openbank.psd2.infrastructure.persistence.RetainedRecord.ACCOUNT_ACCESS
import com.openbank.psd2.infrastructure.persistence.RetainedRecord.APPROVAL_REQUEST
import com.openbank.psd2.infrastructure.persistence.RetainedRecord.PAYMENT_ORDER
import com.openbank.psd2.infrastructure.scheduling.RetentionJob
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

private const val ORDERS = "payment_initiation"
private const val ACCESSES = "ais_access"
private const val REQUESTS = "consent_authorisation"

/** Rows on both sides of the five years, in a real database; the real scheduler runs the job every second. */
abstract class RetentionJobScenario {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var job: RetentionJob

    @BeforeEach
    fun empty() {
        listOf(ORDERS, ACCESSES, REQUESTS).forEach { change("DELETE FROM $it") }
    }

    /** [age] is the time since the last step, [created] the time since the order came in. */
    protected fun order(state: String, age: String, created: String = "9 years"): UUID = UUID.randomUUID().also {
        val rail = if (state == "SUBMITTED") "gen_random_uuid()" else "NULL"
        val approved = if (state == "APPROVED") "clock_timestamp() - interval '$age'" else "NULL"
        change(
            """
            INSERT INTO $ORDERS (id, tpp_id, product, request_id, instruction, instruction_sha256, payer_account_id,
                                 payer_party_id, payer_name, state, rail_payment_id, approved_at, touched_at,
                                 created_at)
            VALUES ('$it', 'PSDCZ-CNB-SYNTHETIC', 'DOMESTIC_CZ', '$it', '{}', repeat('0', 64), gen_random_uuid(),
                    'party', 'Synthetic Payer', '$state', $rail, $approved,
                    clock_timestamp() - interval '$age', clock_timestamp() - interval '$created')
            """,
        )
    }

    protected fun access(age: String): UUID = UUID.randomUUID().also {
        change(
            "INSERT INTO $ACCESSES (id, consent_id, tpp_id, resource, psu_present, accessed_at) VALUES " +
                "('$it', gen_random_uuid(), 'PSDCZ-CNB-SYNTHETIC', 'accounts', FALSE, " +
                "clock_timestamp() - interval '$age')",
        )
    }

    protected fun request(age: String): UUID = UUID.randomUUID().also {
        change(
            "INSERT INTO $REQUESTS (id, tpp_id, party_id, consent_id, created_at) VALUES " +
                "('$it', 'PSDCZ-CNB-SYNTHETIC', 'party', gen_random_uuid(), clock_timestamp() - interval '$age')",
        )
    }

    protected fun ids(table: String): List<UUID> = dataSource.connection.use { connection ->
        val rows = connection.createStatement().executeQuery("SELECT id FROM $table")
        buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) }
    }

    protected fun change(statement: String) {
        dataSource.connection.use { it.createStatement().executeUpdate(statement) }
    }

    protected fun await(ready: () -> Boolean): Boolean {
        val deadline = Instant.now() + Duration.ofSeconds(30)
        while (!ready() && Instant.now() < deadline) Thread.sleep(200)
        return ready()
    }

    protected companion object {
        const val PAST = "5 years 1 day"
        const val JUST_NOW = "0 days"
        const val WITHIN = "4 years 364 days"

        /** Literals only: a profile is loaded by another classloader. */
        fun settings(vararg more: Pair<String, String>): Map<String, String> =
            mapOf("authz.enforce" to "false", "openbank.retention.psd2.cron" to "* * * * * ?") + more
    }
}

@QuarkusTest
@TestProfile(RetentionDeletesIT.Profile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_psd2_retention_it")],
)
class RetentionDeletesIT : RetentionJobScenario() {

    class Profile : QuarkusTestProfile {
        // A batch of one makes every run go through several batches.
        override fun getConfigOverrides(): Map<String, String> = settings(
            "openbank.retention.psd2.enabled" to "true",
            "openbank.retention.psd2.dry-run" to "false",
            "openbank.retention.psd2.batch-size" to "1",
        )
    }

    @Test
    fun `what is past its period goes, what is not final or not past it stays`() {
        // The sweep touches open orders again and again, so a stuck one has an old start and a fresh last step.
        val stuck = listOf(order("AWAITING_PSU", JUST_NOW), order("APPROVED", JUST_NOW))
        val open = stuck + order("APPROVED", JUST_NOW, created = WITHIN)
        val recent = listOf(order("SUBMITTED", WITHIN), order("REJECTED", WITHIN))
        val recentAccess = access(WITHIN)
        val recentRequest = request(WITHIN)
        val old = listOf(order("SUBMITTED", PAST), order("SUBMITTED", PAST), order("REJECTED", PAST))
        val oldAccesses = listOf(access(PAST), access(PAST))
        val oldRequests = listOf(request(PAST), request(PAST))

        val gone = await {
            ids(ORDERS).none(old::contains) &&
                ids(ACCESSES).none(oldAccesses::contains) &&
                ids(REQUESTS).none(oldRequests::contains)
        }

        assertThat(gone).describedAs("the scheduler deletes everything past its period").isTrue()
        assertThat(await { job.unfinished(PAYMENT_ORDER) == 2L }).describedAs("stuck orders are reported").isTrue()
        // Later runs had their turn as well, and these are still here.
        assertThat(ids(ORDERS)).containsExactlyInAnyOrderElementsOf(open + recent)
        assertThat(ids(ACCESSES)).containsExactly(recentAccess)
        assertThat(ids(REQUESTS)).containsExactly(recentRequest)
    }

    @Test
    fun `the audit trail of a deleted order stays`() {
        val old = order("REJECTED", PAST)

        assertThat(await { old !in ids(ORDERS) }).isTrue()

        dataSource.connection.use { connection ->
            val rows = connection.createStatement()
                .executeQuery("SELECT count(*) FROM payment_initiation_audit WHERE initiation_id = '$old'")
            rows.next()
            assertThat(rows.getInt(1)).isEqualTo(1)
        }
    }
}

@QuarkusTest
@TestProfile(RetentionDryRunIT.Profile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_psd2_retention_it")],
)
class RetentionDryRunIT : RetentionJobScenario() {

    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = settings("openbank.retention.psd2.enabled" to "true")
    }

    @Test
    fun `switched on without more it only counts`() {
        val old = listOf(order("SUBMITTED", PAST), order("REJECTED", PAST))
        order("APPROVED", PAST)
        order("SUBMITTED", WITHIN)
        val oldAccess = access(PAST)
        val oldRequest = request(PAST)

        val counted = await {
            job.due(PAYMENT_ORDER) == 2L &&
                job.unfinished(PAYMENT_ORDER) == 1L &&
                job.due(ACCOUNT_ACCESS) == 1L &&
                job.due(APPROVAL_REQUEST) == 1L
        }

        assertThat(counted).describedAs("the job knows what a deletion would remove").isTrue()
        assertThat(ids(ORDERS)).hasSize(4).containsAll(old)
        assertThat(ids(ACCESSES)).containsExactly(oldAccess)
        assertThat(ids(REQUESTS)).containsExactly(oldRequest)
    }
}

@QuarkusTest
@TestProfile(RetentionOffIT.Profile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_psd2_retention_it")],
)
class RetentionOffIT : RetentionJobScenario() {

    class Profile : QuarkusTestProfile {
        // The defaults of application.yaml, with the scheduler running.
        override fun getConfigOverrides(): Map<String, String> = settings()
    }

    @Test
    fun `by default nothing is counted or deleted`() {
        val old = order("SUBMITTED", PAST)
        val oldAccess = access(PAST)

        Thread.sleep(SEVERAL_RUNS_MS)

        assertThat(ids(ORDERS)).containsExactly(old)
        assertThat(ids(ACCESSES)).containsExactly(oldAccess)
        assertThat(job.due(PAYMENT_ORDER)).isNull()
    }

    @Test
    fun `every query searches an index by time`() {
        // Sequential scans off: what remains shows whether the index can be used, not whether it pays off.
        val plans = dataSource.connection.use { connection ->
            val statement = connection.createStatement()
            statement.execute("SET enable_seqscan = off")
            try {
                queries().associateWith { query ->
                    val rows = statement.executeQuery("EXPLAIN " + query.replace("$1", "5").replace("$2", "500"))
                    buildList { while (rows.next()) add(rows.getString(1).trim()) }
                }
            } finally {
                statement.execute("RESET enable_seqscan") // the connection goes back to the pool
            }
        }

        plans.forEach { (query, plan) ->
            println("PLAN of ${query.trim()}\n" + plan.joinToString("\n"))
            assertThat(plan).describedAs(query).anyMatch { it.startsWith("Index Cond") && "now()" in it }
            assertThat(plan).describedAs(query).noneMatch { it.startsWith("Filter") && "now()" in it }
        }
    }

    private fun queries(): List<String> = RetainedRecord.entries.flatMap {
        listOf(PgRetention.dueQuery(it), PgRetention.deleteQuery(it))
    } + PgRetention.unfinishedQuery(PAYMENT_ORDER)

    private companion object {
        const val SEVERAL_RUNS_MS = 4_000L
    }
}
