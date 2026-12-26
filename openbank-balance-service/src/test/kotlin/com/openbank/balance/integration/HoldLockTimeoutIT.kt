// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.integration

import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** A hold that cannot take the pocket lock within 2 seconds answers 503 and reserves nothing. */
@QuarkusTest
@QuarkusTestResource(com.openbank.balance.it.PostgresRedpandaTestResource::class)
@TestSecurity(user = "hold-lock-timeout", roles = ["ROLE_API"])
class HoldLockTimeoutIT {
    @Inject
    lateinit var dataSource: DataSource

    @Test
    fun `a pocket lock held past the timeout answers 503 and a later retry places the hold`() {
        val account = UUID.randomUUID()
        given().contentType("application/json").body(mapOf("currency" to "CZK", "initialAmount" to "200"))
            .post("/api/v1/balances/$account/initialize").then().statusCode(201)
        val reference = UUID.randomUUID().toString()
        val executor = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                lockPocket(connection, account)
                val started = System.nanoTime()
                val blocked = executor.submit<Int> { placeStatus(account, reference) }
                val status = blocked.get(8, TimeUnit.SECONDS)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                assertThat(status).isEqualTo(503)
                assertThat(elapsedMs).isLessThan(3_000)
                assertThat(reserved(account)).isEqualByComparingTo(BigDecimal.ZERO)
                assertThat(holdCount(account)).isZero()
                connection.rollback()
            }
        } finally {
            executor.shutdownNow()
        }
        given().contentType("application/json").body(
            mapOf("currency" to "CZK", "amount" to "100", "reason" to "lock-timeout", "referenceId" to reference),
        ).post("/api/v1/balances/$account/holds").then().statusCode(201)
        assertThat(reserved(account)).isEqualByComparingTo(BigDecimal("100"))
    }

    private fun lockPocket(connection: java.sql.Connection, account: UUID) {
        connection.prepareStatement(
            "SELECT 1 FROM balances WHERE account_id = ? AND currency = 'CZK' FOR UPDATE",
        ).use { statement ->
            statement.setObject(1, account)
            statement.executeQuery().use { check(it.next()) }
        }
    }

    private fun placeStatus(account: UUID, reference: String): Int = given().contentType("application/json").body(
        mapOf("currency" to "CZK", "amount" to "100", "reason" to "lock-timeout", "referenceId" to reference),
    ).post("/api/v1/balances/$account/holds").statusCode

    private fun reserved(account: UUID): BigDecimal = dataSource.connection.use { conn ->
        conn.prepareStatement("SELECT reserved_amount FROM balances WHERE account_id = ?").use { ps ->
            ps.setObject(1, account)
            ps.executeQuery().use { rs ->
                check(rs.next())
                rs.getBigDecimal(1)
            }
        }
    }

    private fun holdCount(account: UUID): Int = dataSource.connection.use { conn ->
        conn.prepareStatement("SELECT count(*) FROM balance_holds WHERE account_id = ?").use { ps ->
            ps.setObject(1, account)
            ps.executeQuery().use { rs ->
                check(rs.next())
                rs.getInt(1)
            }
        }
    }
}
