// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

/**
 * ADR-0394 D6: V38 against real pre-upgrade rows. Migrates to V37, writes a legacy (no context) row
 * and a cross-border context row, then applies V38 and checks the backfill, the host-vs-home rule
 * (now reference data, not a literal) and that the booking context is still immutable.
 */
@Testcontainers
class AccountBookingContextOfferingAxesMigrationIT {

    @Test
    fun `V38 migrates existing contexts to DIRECT, refuses host equal to home and keeps the context immutable`() {
        flyway("37").migrate()
        val legacy = UUID.randomUUID()
        val passported = UUID.randomUUID()
        connect().use { c ->
            insert(c, legacy, null, null)
            insert(c, passported, "AT", "BRANCH")
        }

        assertThat(flyway("38").migrate().migrationsExecuted).isEqualTo(1)

        connect().use { c ->
            assertThat(axes(c, legacy)).isEqualTo(listOf<Any?>(null, null))
            assertThat(axes(c, passported)).isEqualTo(listOf<Any?>("DIRECT", null))

            // Must fail: a cross-border model whose host equals the entity's home.
            val home = c.createStatement().use { s ->
                s.executeQuery("SELECT home_country FROM booking_entity_home").use {
                    it.next()
                    it.getString(1)
                }
            }
            assertThatThrownBy { insert(c, UUID.randomUUID(), home, "FOS", "DIRECT") }
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("host equal to home")
            // And HOME may not book outside the home country.
            assertThatThrownBy { insert(c, UUID.randomUUID(), "AT", "HOME", "DIRECT") }
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("requires host equal to home")
            // An operating model that is not reference data is refused by the FK.
            assertThatThrownBy { insert(c, UUID.randomUUID(), "AT", "SUBSIDIARY", "DIRECT") }
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("fk_account_booking_operating_model")
            // A context without an arrangement is not whole.
            assertThatThrownBy { insert(c, UUID.randomUUID(), "AT", "FOS", null) }
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("chk_account_booking_context_whole")

            // Controls: HOME at home and a cross-border programme row are accepted.
            insert(c, UUID.randomUUID(), home, "HOME", "DIRECT")
            val programmed = UUID.randomUUID()
            insert(c, programmed, "DE", "FOS", "EMBEDDED_PARTNER", UUID.randomUUID())

            // Immutability, including the two new axes.
            for (sql in listOf(
                "UPDATE accounts SET booking_distribution_arrangement = 'TIED_AGENT' WHERE id = ?",
                "UPDATE accounts SET booking_programme_id = gen_random_uuid() WHERE id = ?",
                "UPDATE accounts SET booking_host_country = 'DE' WHERE id = ?",
            )) {
                assertThatThrownBy { update(c, sql, passported) }
                    .isInstanceOf(SQLException::class.java)
                    .hasMessageContaining("booking context is immutable")
            }
            assertThatThrownBy { update(c, "UPDATE accounts SET booking_programme_id = NULL WHERE id = ?", programmed) }
                .hasMessageContaining("booking context is immutable")
            // Control: an unrelated column still updates.
            assertThat(update(c, "UPDATE accounts SET nickname = 'axes' WHERE id = ?", passported)).isEqualTo(1)
        }
    }

    private fun insert(
        c: Connection,
        id: UUID,
        host: String?,
        mode: String?,
        arrangement: String? = UNSET,
        programme: UUID? = null,
    ) {
        val withAxes = arrangement !== UNSET
        val cols = "id, account_number, account_type, party_id, product_id, currency_code, " +
            "booking_bank_id, booking_establishment_id, booking_host_country, booking_mode" +
            if (withAxes) ", booking_distribution_arrangement, booking_programme_id" else ""
        val params = if (withAxes) "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?" else "?, ?, ?, ?, ?, ?, ?, ?, ?, ?"
        c.prepareStatement("INSERT INTO accounts ($cols) VALUES ($params)").use {
            it.setObject(1, id)
            it.setString(2, id.toString().replace("-", ""))
            it.setString(3, "CURRENT")
            it.setObject(4, UUID.randomUUID())
            it.setObject(5, UUID.randomUUID())
            it.setString(6, "EUR")
            it.setObject(7, mode?.let { UUID.randomUUID() })
            it.setObject(8, mode?.let { UUID.randomUUID() })
            it.setString(9, host)
            it.setString(10, mode)
            if (withAxes) {
                it.setString(11, arrangement)
                it.setObject(12, programme)
            }
            it.executeUpdate()
        }
    }

    private fun update(c: Connection, sql: String, id: UUID): Int = c.prepareStatement(sql).use {
        it.setObject(1, id)
        it.executeUpdate()
    }

    private fun axes(c: Connection, id: UUID): List<Any?> = c.prepareStatement(
        "SELECT booking_distribution_arrangement, booking_programme_id FROM accounts WHERE id = ?",
    ).use {
        it.setObject(1, id)
        it.executeQuery().use { r ->
            r.next()
            listOf(r.getString(1), r.getObject(2))
        }
    }

    private fun connect(): Connection =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)

    private fun flyway(target: String): Flyway = Flyway.configure()
        .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        .locations("classpath:db/migration")
        .target(target)
        .load()

    companion object {
        private val UNSET = String(charArrayOf('-'))

        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:18.6-alpine")
            .withUsername("openbank")
            .withPassword("openbank_secret")
    }
}
