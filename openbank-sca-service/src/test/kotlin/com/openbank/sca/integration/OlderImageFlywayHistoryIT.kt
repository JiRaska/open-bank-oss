// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.integration

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.exception.FlywayValidateException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

/**
 * What an older image does to a database that a newer one has migrated, with and without
 * `quarkus.flyway.ignore-future-migrations`.
 *
 * The older image is this service's migration directory without its newest file. The test runs Flyway
 * itself in the order Quarkus uses at start (repair, then migrate) and passes the pattern Quarkus derives
 * from the setting. It proves neither that Quarkus reads the environment variable nor that the older code
 * works on the newer schema; the second has to be checked for each migration.
 */
class OlderImageFlywayHistoryIT {
    @TempDir
    lateinit var older: Path

    private val firstScript = requireNotNull(javaClass.getResource("/db/migration/V1__init_sca.sql"))
    private val all: Path = Path.of(firstScript.toURI()).parent

    @Test
    fun `with the setting an older image starts and keeps the newer history row`() = onNewerSchema { db, newest ->
        val image = db.flyway(older, ignoreFuture = true)
        image.repair()
        image.migrate()

        assertThat(db.historyTypes(newest)).containsExactly("SQL")
        assertThat(db.flyway(all, ignoreFuture = true).migrate().migrationsExecuted).isZero()
    }

    @Test
    fun `without the setting repair marks the newer migration deleted and it would run again`() =
        onNewerSchema { db, newest ->
            val image = db.flyway(older, ignoreFuture = false)
            image.repair()
            image.migrate()

            assertThat(db.historyTypes(newest)).containsExactly("SQL", "DELETE")
            assertThat(db.flyway(all, ignoreFuture = false).info().pending().map { it.version.version })
                .containsExactly(newest)
        }

    @Test
    fun `without repair the older image starts only with the setting`() = onNewerSchema { db, newest ->
        assertThatThrownBy { db.flyway(older, ignoreFuture = false).migrate() }
            .isInstanceOf(FlywayValidateException::class.java)
            .hasMessageContaining("Detected applied migration not resolved locally: $newest.")

        db.flyway(older, ignoreFuture = true).migrate()

        assertThat(db.historyTypes(newest)).containsExactly("SQL")
    }

    private fun onNewerSchema(check: (PostgreSQLContainer<*>, String) -> Unit) {
        val scripts = Files.list(all).use { files -> files.filter { it.toString().endsWith(".sql") }.toList() }
        val newest = scripts.maxOf(::version)
        scripts.filter { version(it) < newest }.forEach { Files.copy(it, older.resolve(it.fileName)) }

        PostgreSQLContainer("postgres:18.6-alpine").withUsername("openbank").use { db ->
            db.start()
            db.flyway(all, ignoreFuture = false).migrate()
            check(db, newest.toString())
        }
    }

    private fun version(script: Path): Int = script.fileName.toString().removePrefix("V").substringBefore("__").toInt()

    private fun PostgreSQLContainer<*>.flyway(migrations: Path, ignoreFuture: Boolean): Flyway = Flyway.configure()
        .dataSource(jdbcUrl, username, password)
        .locations("filesystem:$migrations")
        .ignoreMigrationPatterns(*(if (ignoreFuture) arrayOf("*:Future") else emptyArray<String>()))
        .load()

    private fun PostgreSQLContainer<*>.historyTypes(version: String): List<String> =
        DriverManager.getConnection(jdbcUrl, username, password).use { connection ->
            connection.prepareStatement(
                "SELECT type FROM flyway_schema_history WHERE version = ? ORDER BY installed_rank",
            ).use { query ->
                query.setString(1, version)
                query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
        }
}
