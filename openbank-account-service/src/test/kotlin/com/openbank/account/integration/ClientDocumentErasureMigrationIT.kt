// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.sql.Connection
import java.sql.DriverManager
import java.time.LocalDate
import java.util.UUID

/**
 * The erasure migration must replace the table migration's immutable trigger before backfilling a
 * real pre-upgrade row. Both are found by description, so renumbering cannot test the wrong pair.
 */
@Testcontainers
class ClientDocumentErasureMigrationIT {

    @Test
    fun `a document stored before the erasure migration gets its retention deadline backfilled`() {
        flyway(versionOf(TABLE)).migrate()
        assertThat(flyway("latest").info().current().description).isEqualTo(TABLE)
        val request = UUID.randomUUID()
        val document = UUID.randomUUID()
        connect().use { c ->
            seedRequest(c, request)
            c.prepareStatement(
                "INSERT INTO protected_account_client_documents (id, request_id, document_kind, reference, " +
                    "file_name, content_type, size_bytes, content, supplied_by, supplied_at) VALUES " +
                    "(?, ?, 'IDENTITY_DOCUMENT', 'legacy-ref', 'legacy.pdf', 'application/pdf', 4, " +
                    "decode('25504446', 'hex'), 'front-op', '2020-01-02T03:04:05Z')",
            ).use {
                it.setObject(1, document)
                it.setObject(2, request)
                it.executeUpdate()
            }
        }

        flyway(versionOf(ERASURE)).migrate()
        assertThat(flyway("latest").info().current().description).isEqualTo(ERASURE)

        connect().use { c ->
            c.prepareStatement(
                "SELECT retain_until, erased_at, content FROM protected_account_client_documents WHERE id = ?",
            ).use {
                it.setObject(1, document)
                it.executeQuery().use { row ->
                    assertThat(row.next()).isTrue()
                    assertThat(row.getTimestamp(1).toInstant())
                        .isEqualTo(java.time.Instant.parse("2027-01-02T03:04:05Z"))
                    assertThat(row.getTimestamp(2)).isNull()
                    assertThat(row.getBytes(3)).isEqualTo(byteArrayOf(0x25, 0x50, 0x44, 0x46))
                }
            }
        }
    }

    private fun seedRequest(c: Connection, id: UUID) {
        c.prepareStatement(
            "INSERT INTO protected_account_requests (id, party_id, debtor_legal_name, " +
                "declared_no_other_protected_account, requested_on, due_by, operational_due_by, status, " +
                "court_notice_reference, court_notice_received_on, court_notice_payer_account, " +
                "court_notice_enforced_account, court_notice_recorded_by, court_notice_source_message_id, " +
                "court_notice_verification, court_notice_approval_evidence_version, proposed_by, created_at) " +
                "VALUES (?, ?, 'Jan Dlužník', true, ?, ?, ?, 'PENDING_APPROVAL', 'ref', ?, '123/0100', " +
                "'456/0300', 'intake-x', ?, 'VERIFIED', 'evidence-v1', 'legal-maker', now())",
        ).use {
            val today = LocalDate.parse("2020-01-02")
            it.setObject(1, id)
            it.setObject(2, UUID.randomUUID())
            it.setObject(3, today)
            it.setObject(4, today.plusDays(9))
            it.setObject(5, today.plusDays(9))
            it.setObject(6, today)
            it.setString(7, "dm-${UUID.randomUUID()}")
            it.executeUpdate()
        }
    }

    private fun connect(): Connection =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)

    private fun versionOf(description: String): String =
        flyway("latest").info().all().single { it.description == description }.version.version

    private fun flyway(target: String): Flyway = Flyway.configure()
        .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        .locations("classpath:db/migration")
        .target(target)
        .load()

    companion object {
        const val TABLE = "protected account client documents"
        const val ERASURE = "protected account client document erasure"

        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:18.6-alpine")
            .withUsername("openbank")
            .withPassword("openbank_secret")
    }
}
