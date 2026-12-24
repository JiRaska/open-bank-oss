// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * #16898: the step that removes the plaintext must refuse while one value is not proven recoverable.
 *
 * Flyway has already run it on an empty table here, so the script runs again on a temporary `parties`,
 * which PostgreSQL resolves before the real one and which ends with the connection.
 */
@QuarkusTest
@TestProfile(PartyTaxIdContractMigrationIT.Profile::class)
class PartyTaxIdContractMigrationIT {

    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun getConfigOverrides() = mapOf("openbank.outbox.dispatch-enabled" to "false")
        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaTestResource::class.java,
                mapOf("db" to "openbank_party_tax_id_contract_it"),
            ),
        )
    }

    @Inject lateinit var dataSource: DataSource

    private val script = checkNotNull(
        javaClass.getResource("/db/migration/V34__party_tax_id_clear_plaintext.sql"),
    ).readText()

    @Test
    fun `verified plaintext is removed and its ciphertext stays`() = onCopy { c ->
        c.row(1, "'CZ1'", "'vault:v1:a'", "'idx'", "now()")
        c.row(2, "NULL", "'vault:v1:b'", "'idx'", "NULL")
        c.row(3, "''", "NULL", "NULL", "NULL")

        c.createStatement().execute(script)

        assertThat(c.count("tax_id IS NOT NULL")).isZero()
        assertThat(c.count("tax_id_ciphertext IS NOT NULL")).isEqualTo(2)
    }

    @Test
    fun `one unverified row stops the whole step`() = onCopy { c ->
        c.row(1, "'CZ1'", "'vault:v1:a'", "'idx'", "now()")
        c.row(2, "'CZ2'", "'vault:v1:b'", "'idx'", "NULL")

        refuses(c, plaintextRows = 2)
    }

    @Test
    fun `a verified mark without a ciphertext or an index is not enough`() {
        onCopy { c ->
            c.row(1, "'CZ1'", "NULL", "'idx'", "now()")
            refuses(c, plaintextRows = 1)
        }
        onCopy { c ->
            c.row(1, "'CZ1'", "'vault:v1:a'", "NULL", "now()")
            refuses(c, plaintextRows = 1)
        }
    }

    private fun refuses(c: Connection, plaintextRows: Long) {
        assertThatThrownBy { c.createStatement().execute(script) }
            .isInstanceOf(SQLException::class.java)
            .hasMessageContaining("tax_id backfill is not verified")
            .hasMessageNotContaining("CZ")
        assertThat(c.count("tax_id IS NOT NULL")).isEqualTo(plaintextRows)
    }

    private fun onCopy(test: (Connection) -> Unit) = dataSource.connection.use { c ->
        c.createStatement().execute("CREATE TEMP TABLE parties AS SELECT * FROM parties WITH NO DATA")
        try {
            test(c)
        } finally {
            c.createStatement().execute("DROP TABLE pg_temp.parties")
        }
    }

    private fun Connection.row(id: Int, plain: String, cipher: String, index: String, verified: String) {
        createStatement().executeUpdate(
            "INSERT INTO parties (id, tax_id, tax_id_ciphertext, tax_id_blind_index, tax_id_verified_at) " +
                "VALUES ($id, $plain, $cipher, $index, $verified)",
        )
    }

    private fun Connection.count(condition: String): Long =
        createStatement().executeQuery("SELECT count(*) FROM parties WHERE $condition").use {
            it.next()
            it.getLong(1)
        }
}
