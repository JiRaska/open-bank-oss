// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.integration

import com.openbank.libs.api.pagination.CursorEncoder
import com.openbank.transaction.it.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured
import io.restassured.response.ValidatableResponse
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** `GET /api/v1/transactions` over HTTP against a real PostgreSQL: the cursor and the order (#20454). */
@QuarkusTest
@QuarkusTestResource(PostgresRedpandaTestResource::class)
class TransactionListPagingIT {
    @ConfigProperty(name = "quarkus.datasource.jdbc.url")
    lateinit var jdbcUrl: String

    @ConfigProperty(name = "quarkus.datasource.username")
    lateinit var jdbcUser: String

    @ConfigProperty(name = "quarkus.datasource.password")
    lateinit var jdbcPassword: String

    private val account = UUID.randomUUID()
    private val noon = OffsetDateTime.of(2026, 3, 10, 12, 0, 0, 0, ZoneOffset.UTC)

    @Test
    @TestSecurity(user = OPERATOR, roles = ["ROLE_OPERATOR"])
    fun `several pages return every transaction of the account once, newest first`() {
        val expected = (0L until 7L).map { age ->
            insert(noon.minusMinutes(age), source = account.takeIf { age % 2 == 0L }, target = account)
        }
        insert(noon, source = null, target = UUID.randomUUID())

        assertThat(pages(limit = 3)).isEqualTo(expected.chunked(3))
    }

    @Test
    @TestSecurity(user = OPERATOR, roles = ["ROLE_OPERATOR"])
    fun `equal times are ordered by id and none is skipped or repeated at a page boundary`() {
        val newest = insert(noon.plusMinutes(1))
        val sameTime = List(5) { insert(noon) }
        val oldest = insert(noon.minusMinutes(1))
        // PostgreSQL orders uuid by its bytes, which is the order of the text form, not of java.util.UUID.
        val expected = listOf(newest) + sameTime.sortedByDescending { it.toString() } + oldest

        val pages = pages(limit = 2)

        assertThat(pages.flatten()).containsExactlyElementsOf(expected)
        assertThat(pages.map { it.size }).containsExactly(2, 2, 2, 1)
    }

    @Test
    @TestSecurity(user = OPERATOR, roles = ["ROLE_OPERATOR"])
    fun `the search orders equal times by id, so its pages neither skip nor repeat one`() {
        val sameTime = List(9) { insert(noon) }

        val found = (0 until 9 step 2).flatMap { offset ->
            RestAssured.given().queryParam("accountId", account).queryParam("limit", 2).queryParam("offset", offset)
                .get("/api/v1/transactions/search").then().statusCode(OK).ids()
        }

        assertThat(found).containsExactlyElementsOf(sameTime.sortedByDescending { it.toString() })
    }

    @Test
    @TestSecurity(user = OPERATOR, roles = ["ROLE_OPERATOR"])
    fun `a transaction booked between two requests does not move the next page`() {
        val before = (0L until 4L).map { insert(noon.minusMinutes(it)) }
        val first = page(limit = 2, cursor = null).statusCode(OK)
        val booked = insert(noon.plusMinutes(1))

        val second = page(limit = 2, cursor = first.nextCursor()).statusCode(OK)

        assertThat(first.ids()).containsExactly(before[0], before[1])
        assertThat(second.ids()).containsExactly(before[2], before[3])
        assertThat(second.nextCursor()).isNull()
        assertThat(page(limit = 2, cursor = null).statusCode(OK).ids()).containsExactly(booked, before[0])
    }

    @Test
    @TestSecurity(user = OPERATOR, roles = ["ROLE_OPERATOR"])
    fun `a cursor of another account, an unknown one and a malformed one are refused alike`() {
        insert(noon)
        val foreign = insert(noon.plusMinutes(1), source = null, target = UUID.randomUUID())
        val refusals = listOf(foreign, UUID.randomUUID()).map { id ->
            page(limit = 2, cursor = CursorEncoder.encode(id.toString())).statusCode(BAD_REQUEST)
                .extract().jsonPath()
        }
        page(limit = 2, cursor = CursorEncoder.encode("not-a-transaction-id")).statusCode(BAD_REQUEST)

        refusals.forEach { assertThat(it.getList<Any>("data")).isNull() }
        assertThat(refusals[0].getString("message")).isEqualTo(refusals[1].getString("message"))
            .doesNotContain(foreign.toString())
    }

    /** Follows the cursor to the end. The bound turns a cursor that does not advance into a failure. */
    private fun pages(limit: Int): List<List<UUID>> = buildList {
        var cursor: String? = null
        do {
            assertThat(size).describedAs("pages read").isLessThan(MAX_PAGES)
            val page = page(limit, cursor).statusCode(OK)
            add(page.ids())
            cursor = page.nextCursor()
        } while (cursor != null)
    }

    private fun page(limit: Int, cursor: String?): ValidatableResponse {
        val request = RestAssured.given().queryParam("accountId", account).queryParam("limit", limit)
        cursor?.let { request.queryParam("cursor", it) }
        return request.get("/api/v1/transactions").then()
    }

    private fun ValidatableResponse.ids(): List<UUID> =
        extract().jsonPath().getList<String>("data.id").map(UUID::fromString)

    private fun ValidatableResponse.nextCursor(): String? = extract().jsonPath().getString("pagination.nextCursor")

    private fun insert(initiatedAt: OffsetDateTime, source: UUID? = null, target: UUID? = account): UUID {
        val id = UUID.randomUUID()
        connection().use { connection ->
            connection.prepareStatement(INSERT).use { statement ->
                listOf(id, "PG-${id.toString().take(REFERENCE_LENGTH)}", source, target, initiatedAt, "paging-$id")
                    .forEachIndexed { index, value ->
                        // The type is stated because an account may be null.
                        if (value is String) {
                            statement.setString(index + 1, value)
                        } else {
                            val type = if (value is OffsetDateTime) TIMESTAMP_TYPE else java.sql.Types.OTHER
                            statement.setObject(index + 1, value, type)
                        }
                    }
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
        }
        return id
    }

    private fun connection(): Connection = DriverManager.getConnection(jdbcUrl, jdbcUser, jdbcPassword)

    private companion object {
        const val OPERATOR = "00000000-0000-0000-0000-000000000099"
        const val OK = 200
        const val BAD_REQUEST = 400
        const val MAX_PAGES = 10
        const val REFERENCE_LENGTH = 30
        const val TIMESTAMP_TYPE = java.sql.Types.TIMESTAMP_WITH_TIMEZONE
        const val INSERT = """
            INSERT INTO transactions (id, reference_number, source_account_id, target_account_id, initiated_at,
                idempotency_key, type, amount, currency_code, base_amount, base_currency_code, status,
                value_date, booking_date)
            VALUES (?, ?, ?, ?, ?, ?, 'CREDIT', 100, 'CZK', 100, 'CZK', 'COMPLETED', DATE '2026-03-10', DATE '2026-03-10')
        """
    }
}
