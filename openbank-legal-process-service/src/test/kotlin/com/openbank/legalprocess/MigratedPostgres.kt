// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess

import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.postgresql.PostgreSQLContainer

/** A Postgres container with every committed migration applied, in version order. */
class MigratedPostgres(migrations: List<String> = MIGRATIONS) : AutoCloseable {
    private val postgres = PostgreSQLContainer("postgres:18.6-alpine").also { it.start() }
    val dataSource = PGSimpleDataSource().apply {
        setURL(postgres.jdbcUrl)
        user = postgres.username
        password = postgres.password
    }

    init {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                migrations.forEach { name ->
                    statement.execute(checkNotNull(javaClass.getResource("/db/migration/$name")).readText())
                }
            }
        }
    }

    fun <T> scalar(sql: String, vararg parameters: Any?): T? = dataSource.connection.use { db ->
        db.prepareStatement(sql).use { statement ->
            parameters.forEachIndexed { i, p -> statement.setObject(i + 1, p) }
            statement.executeQuery().use { row ->
                check(row.next())
                @Suppress("UNCHECKED_CAST")
                row.getObject(1) as? T
            }
        }
    }

    override fun close() = postgres.stop()

    companion object {
        val MIGRATIONS = listOf(
            "V1__legal_delivery_inbox.sql",
            "V2__isds_signed_evidence.sql",
            "V3__legal_inbox_review.sql",
            "V4__isds_poll_history.sql",
            "V5__isds_verification_delivery_tracking.sql",
            "V6__legal_reply_outbound.sql",
            "V7__court_notice_attestation.sql",
            "V8__legal_case_core.sql",
            "V9__court_notification_obligation.sql",
            "V10__legal_restriction_effects.sql",
            "V11__legal_reply_send_failed.sql",
            "V12__admin_legal_elevation.sql",
            "V13__admin_elevation_chain_head.sql",
            "V14__admin_elevation_external_anchor_outbox.sql",
            "V16__admin_elevation_requester_and_reject.sql",
            "V17__admin_elevation_restricted_scope.sql",
            "V18__admin_elevation_single_case.sql",
            "V19__two_person_token_subject.sql",
        )
    }
}
