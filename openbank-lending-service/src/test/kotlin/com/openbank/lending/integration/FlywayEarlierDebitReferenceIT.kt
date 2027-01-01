// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.UUID
import javax.sql.DataSource

/** V48 marks exactly the loans that exist when it runs; every later loan gets the default. */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class FlywayEarlierDebitReferenceIT {
    @Inject lateinit var dataSource: DataSource

    @Test
    fun `existing loans are marked and later loans are not`() {
        val schema = "v48_${UUID.randomUUID().toString().replace("-", "")}"
        val application = UUID.randomUUID()
        val existing = UUID.randomUUID()
        val later = UUID.randomUUID()
        try {
            flyway(schema, target = "46").migrate()
            execute(
                "INSERT INTO $schema.loan_application (id, party_id, requested_amount, currency, " +
                    "nominal_annual_rate, term_periods, first_due_date, status, proposed_by) " +
                    "VALUES ('$application', '${UUID.randomUUID()}', 1000.00, 'CZK', 0.05, 12, " +
                    "DATE '2026-03-01', 'DISBURSED', 'v48-it')",
            )
            insertLoan(schema, existing, application)

            flyway(schema, target = "48").migrate()
            insertLoan(schema, later, application)

            assertThat(marked(schema, existing)).isTrue()
            assertThat(marked(schema, later)).isFalse()
        } finally {
            execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    private fun flyway(schema: String, target: String): Flyway = Flyway.configure()
        .dataSource(dataSource)
        .locations("filesystem:${Path.of("src/main/resources/db/migration").toAbsolutePath()}")
        .schemas(schema)
        .defaultSchema(schema)
        .createSchemas(true)
        .target(target)
        .cleanDisabled(true)
        .load()

    private fun insertLoan(schema: String, id: UUID, application: UUID) = execute(
        "INSERT INTO $schema.loan (id, application_id, party_id, principal, currency, nominal_annual_rate, " +
            "term_periods, periods_per_year, method, first_due_date, status, disbursed_at) " +
            "VALUES ('$id', '$application', '${UUID.randomUUID()}', 1000.00, 'CZK', 0.05, 12, 12, 'ANNUITY', " +
            "DATE '2026-03-01', 'ACTIVE', now())",
    )

    private fun execute(sql: String) {
        dataSource.connection.use { c ->
            c.createStatement().use { s ->
                // The V24 contract-number trigger names its objects unqualified.
                val schema = Regex("INTO (v48_[0-9a-f]+)\\.").find(sql)?.groupValues?.get(1)
                schema?.let { s.execute("SET search_path TO $it") }
                s.execute(sql)
                s.execute("RESET search_path")
            }
        }
    }

    private fun marked(schema: String, loan: UUID): Boolean = dataSource.connection.use { c ->
        c.createStatement().use { s ->
            s.executeQuery("SELECT keeps_earlier_debit_reference FROM $schema.loan WHERE id = '$loan'").use { rows ->
                check(rows.next())
                rows.getBoolean(1)
            }
        }
    }
}
