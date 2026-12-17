// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.balance.integration

import com.openbank.balance.application.port.`in`.AccountBookedChange
import com.openbank.balance.application.port.`in`.LedgerProjectionUseCase
import com.openbank.balance.application.port.out.BalanceRepository
import com.openbank.balance.application.port.out.HoldRepository
import com.openbank.balance.domain.model.BalanceEvent
import com.openbank.balance.domain.model.BalanceEventType
import com.openbank.balance.domain.model.BalanceHold
import com.openbank.balance.it.PostgresRedpandaTestResource
import com.openbank.libs.domain.money.Money
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.restassured.response.Response
import io.smallrye.mutiny.coroutines.asUni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.Connection
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(PostgresRedpandaTestResource::class)
@QuarkusTestResource(BalanceOutboxWriteIT.DispatcherOffResource::class)
@TestSecurity(user = "snapshot-probe", roles = ["ROLE_API"])
class HoldSnapshotConcurrencyIT {
    @Inject lateinit var balances: BalanceRepository

    @Inject lateinit var holds: HoldRepository

    @Inject lateinit var projection: LedgerProjectionUseCase

    @Test
    fun `hold prepared before a projection cannot overwrite the newly booked funds`() {
        val account = UUID.randomUUID()
        given().contentType("application/json").body(mapOf("currency" to "CZK", "initialAmount" to "1000"))
            .post("/api/v1/balances/$account/initialize").then().statusCode(201)
        val original = onContext { requireNotNull(balances.findByAccountIdAndCurrency(account, "CZK")) }
        val reserved = original.withReservation(BigDecimal("100"))
        val hold = BalanceHold(
            UUID.randomUUID(), account, BigDecimal("100"), "CZK", "test reservation", UUID.randomUUID().toString(),
            null, OffsetDateTime.parse("2026-01-01T00:00:00Z"), null,
        )
        val event = BalanceEvent(
            UUID.randomUUID(), BalanceEventType.HOLD_PLACED, account, "CZK", hold.amount,
            reserved.bookedAmount, reserved.availableAmount, reserved.reservedAmount, hold.createdAt,
            "system:test", "SYSTEM", "balance-service",
        )
        onContext {
            projection.apply(
                AccountBookedChange(
                    account,
                    Money.of(BigDecimal("50"), "CZK"),
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    LocalDate.of(2026, 1, 1),
                    1,
                ),
            )
        }
        assertThatThrownBy { onContext { holds.saveWithEvent(hold, reserved, event) } }
            .isInstanceOf(jakarta.persistence.OptimisticLockException::class.java)
        val current = onContext { requireNotNull(balances.findByAccountIdAndCurrency(account, "CZK")) }
        assertThat(current.bookedAmount).isEqualByComparingTo("1050")
        assertThat(current.availableAmount).isEqualByComparingTo("1050")
        assertThat(current.reservedAmount).isEqualByComparingTo("0")
        assertThat(onContext { holds.findById(hold.id) }).isNull()
    }

    @Test
    fun `overdraft prepared before projection cannot overwrite the newly booked funds`() {
        val account = UUID.randomUUID()
        given().contentType("application/json").body(mapOf("currency" to "CZK", "initialAmount" to "1000"))
            .post("/api/v1/balances/$account/initialize").then().statusCode(201)
        val original = onContext { requireNotNull(balances.findByAccountIdAndCurrency(account, "CZK")) }
        val updated = original.copy(arrangedOverdraftLimit = BigDecimal("100"), version = original.version + 1)
        onContext {
            projection.apply(
                AccountBookedChange(
                    account,
                    Money.of(BigDecimal("50"), "CZK"),
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    LocalDate.of(2026, 1, 1),
                    1,
                ),
            )
        }
        assertThatThrownBy { onContext { balances.update(updated) } }
            .isInstanceOf(jakarta.persistence.OptimisticLockException::class.java)
        val current = onContext { requireNotNull(balances.findByAccountIdAndCurrency(account, "CZK")) }
        assertThat(current.bookedAmount).isEqualByComparingTo("1050")
        assertThat(current.availableAmount).isEqualByComparingTo("1050")
        assertThat(current.arrangedOverdraftLimit).isEqualByComparingTo("0")
    }

    @Test
    fun `release prepared across projection cannot release another holds funds`() {
        val account = UUID.randomUUID()
        val transaction = UUID.randomUUID()
        given().contentType("application/json").body(mapOf("currency" to "CZK", "initialAmount" to "1000"))
            .post("/api/v1/balances/$account/initialize").then().statusCode(201)
        fun reserve(reference: UUID): UUID {
            val id = given().contentType("application/json").body(
                mapOf(
                    "currency" to "CZK",
                    "amount" to "100",
                    "reason" to "test cover",
                    "referenceId" to reference.toString(),
                ),
            ).post("/api/v1/balances/$account/holds").then().statusCode(201).extract().path<String>("id")
            return UUID.fromString(id)
        }
        val id = reserve(transaction)
        reserve(UUID.randomUUID())
        val original = onContext { requireNotNull(holds.findById(id)) }
        onContext {
            projection.apply(
                AccountBookedChange(
                    account,
                    Money.of(BigDecimal("-100"), "CZK"),
                    UUID.randomUUID(),
                    transaction,
                    LocalDate.of(2026, 1, 1),
                    1,
                ),
            )
        }
        val current = onContext { requireNotNull(balances.findByAccountIdAndCurrency(account, "CZK")) }
        val attempted = current.releaseReservation(original.amount)
        val release = original.copy(releasedAt = OffsetDateTime.now())
        val event = BalanceEvent(
            UUID.randomUUID(), BalanceEventType.HOLD_RELEASED, account, "CZK", original.amount,
            attempted.bookedAmount, attempted.availableAmount, attempted.reservedAmount,
            requireNotNull(
                release.releasedAt,
            ),
            "system:test", "SYSTEM", "balance-service",
        )
        onContext { holds.releaseWithEvent(release, attempted, event) }
        val after = onContext { requireNotNull(balances.findByAccountIdAndCurrency(account, "CZK")) }
        assertThat(after.bookedAmount).isEqualByComparingTo("900")
        assertThat(after.availableAmount).isEqualByComparingTo("800")
        assertThat(after.reservedAmount).isEqualByComparingTo("100")
    }

    @Inject lateinit var dataSource: DataSource

    @Test
    fun `concurrent HTTP holds share fresh cover and keep the natural key on the pocket`() {
        val account = UUID.randomUUID()
        initialize(account)
        val references = List(3) { UUID.randomUUID().toString() }
        val responses = reserveConcurrently(account, references)
        assertThat(responses.map { it.statusCode }).containsExactlyInAnyOrder(201, 201, 422)
        val successful = responses.first { it.statusCode == 201 }.jsonPath()
        val acceptedReference = successful.getString("referenceId")
        val replay = reserve(account, acceptedReference).then().statusCode(201).extract()
        assertThat(replay.path<String>("id")).isEqualTo(successful.getString("id"))
        assertThat(readCount("SELECT count(*) FROM balance_holds WHERE account_id = '$account'")).isEqualTo(2)
        assertThat(
            readCount(
                "SELECT count(*) FROM balance_outbox WHERE aggregate_id = '$account' AND event_type = 'HOLD_PLACED'",
            ),
        ).isEqualTo(2)
        val pocket = onContext { requireNotNull(balances.findByAccountIdAndCurrency(account, "CZK")) }
        assertThat(pocket.bookedAmount).isEqualByComparingTo("200")
        assertThat(pocket.availableAmount).isEqualByComparingTo("0")
        assertThat(pocket.reservedAmount).isEqualByComparingTo("200")

        val other = UUID.randomUUID()
        reserve(other, acceptedReference).then().statusCode(404)
        initialize(other)
        val independent = reserve(other, acceptedReference).then().statusCode(201).extract()
        assertThat(independent.path<String>("id")).isNotEqualTo(successful.getString("id"))
    }

    @Test
    fun `concurrent first requests with the same natural key place one hold`() {
        val account = UUID.randomUUID()
        initialize(account)
        val reference = UUID.randomUUID().toString()
        val responses = reserveConcurrently(account, listOf(reference, reference))
        val holdsReturned = responses.map { it.then().statusCode(201).extract().jsonPath() }
        assertThat(holdsReturned.map { it.getString("referenceId") }).containsOnly(reference)
        val firstId = UUID.fromString(holdsReturned.first().getString("id"))
        assertThat(holdsReturned.map { UUID.fromString(it.getString("id")) }).containsOnly(firstId)
        assertThat(readCount("SELECT count(*) FROM balance_holds WHERE account_id = '$account'")).isEqualTo(1)
        assertThat(onContext { requireNotNull(holds.findById(firstId)).amount }).isEqualByComparingTo("100")
        assertThat(
            readCount(
                "SELECT count(*) FROM balance_outbox WHERE aggregate_id = '$account' AND event_type = 'HOLD_PLACED'",
            ),
        ).isEqualTo(1)
        val pocket = onContext { requireNotNull(balances.findByAccountIdAndCurrency(account, "CZK")) }
        assertThat(pocket.bookedAmount).isEqualByComparingTo("200")
        assertThat(pocket.availableAmount).isEqualByComparingTo("100")
        assertThat(pocket.reservedAmount).isEqualByComparingTo("100")
    }

    private fun reserveConcurrently(account: UUID, references: List<String>): List<Response> {
        val executor = Executors.newFixedThreadPool(references.size)
        return try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                val lockOwner = lockPocket(connection, account)
                val pending = references.map { reference ->
                    executor.submit<Response> { reserve(account, reference) }
                }
                // Follow PostgreSQL's wait chain to the fixture lock. A queued writer can block another.
                awaitConcurrentPocketWriters(lockOwner)
                connection.commit()
                pending.map { it.get(20, TimeUnit.SECONDS) }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun lockPocket(connection: Connection, account: UUID): Int = connection.prepareStatement(
        "SELECT pg_backend_pid() FROM balances WHERE account_id = ? AND currency = 'CZK' FOR UPDATE",
    ).use { statement ->
        statement.setObject(1, account)
        statement.executeQuery().use {
            check(it.next())
            it.getInt(1)
        }
    }

    private fun initialize(account: UUID) {
        given().contentType("application/json").body(mapOf("currency" to "CZK", "initialAmount" to "200"))
            .post("/api/v1/balances/$account/initialize").then().statusCode(201)
    }

    private fun reserve(account: UUID, reference: String): Response = given().contentType("application/json").body(
        mapOf("currency" to "CZK", "amount" to "100", "reason" to "test cover", "referenceId" to reference),
    ).post("/api/v1/balances/$account/holds")

    private fun readCount(sql: String): Int = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
    }

    private fun awaitConcurrentPocketWriters(lockOwner: Int) {
        val sql = """
            WITH RECURSIVE blocked(pid) AS (
                SELECT $lockOwner
                UNION
                SELECT activity.pid
                FROM pg_stat_activity activity JOIN blocked
                    ON blocked.pid = ANY(pg_blocking_pids(activity.pid))
                WHERE activity.wait_event_type = 'Lock' AND activity.query ILIKE '%balances%'
            )
            SELECT count(*) FROM blocked WHERE pid <> $lockOwner
        """.trimIndent()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (readCount(sql) >= 2) return
            Thread.sleep(25)
        }
        error("Concurrent HTTP writers did not reach the locked balance row")
    }

    private fun <T> onContext(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }
}
