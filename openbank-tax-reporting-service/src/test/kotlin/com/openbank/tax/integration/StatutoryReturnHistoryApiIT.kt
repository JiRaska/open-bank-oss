// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.tax.domain.returns.Periodicity
import com.openbank.tax.domain.returns.ReportingPeriod
import com.openbank.tax.domain.returns.StatutoryReturn
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasSize
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.security.MessageDigest
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The reporting officer's register through real HTTP, CDI security, Flyway and Postgres: the
 * keyset query, the filters, the correction chain, the timeline and the attested artefact.
 * Rows are seeded by JDBC — assembly needs upstream sources this boot does not have, and the
 * register reads whatever the lifecycle left in the table.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_tax_reporting_history_it")],
    restrictToAnnotatedClass = true,
)
@QuarkusTestResource(StatutoryReturnMessagingTestResource::class)
@TestProfile(StatutoryReturnHistoryApiIT.HistoryProfile::class)
class StatutoryReturnHistoryApiIT {
    class HistoryProfile : QuarkusTestProfile

    private val path = "/api/v1/statutory-returns"
    private val july = ReportingPeriod(Periodicity.MONTH, LocalDate.of(2026, 7, 31))
    private val june = ReportingPeriod(Periodicity.MONTH, LocalDate.of(2026, 6, 30))
    private val r1 = UUID.fromString("00000000-0000-0000-0000-00000000a001")
    private val r2 = UUID.fromString("00000000-0000-0000-0000-00000000a002")
    private val juneId = UUID.fromString("00000000-0000-0000-0000-00000000a003")
    private val values = mapOf("total_assets" to BigDecimal("10.50"))

    @BeforeEach
    fun seed() {
        jdbc { c -> c.createStatement().use { it.executeUpdate("delete from statutory_return") } }
        insert(r1, july, 1, "REJECTED", Instant.parse("2026-08-05T09:00:00Z"), acknowledged = "XSD line 3")
        insert(r2, july, 2, "ASSEMBLED", Instant.parse("2026-08-06T09:00:00Z"))
        insert(juneId, june, 1, "ACKNOWLEDGED", Instant.parse("2026-07-05T09:00:00Z"), acknowledged = "ACK-6")
    }

    @Test
    fun `anonymous caller cannot read the register`() {
        Given { this } When { get("$path/history") } Then { statusCode(401) }
        Given { this } When { get("$path/$r1/artefact") } Then { statusCode(401) }
    }

    @Test
    @TestSecurity(user = "auditor", roles = ["ROLE_AUDITOR"])
    fun `the register pages newest-first by keyset with no gap or repeat`() {
        val first = Given { queryParam("limit", 2) } When { get("$path/history") } Then {
            statusCode(200)
            body("data.id", contains(r2.toString(), r1.toString()))
            body("pagination.hasNextPage", equalTo(true))
        } Extract { path<String>("pagination.nextCursor") }

        Given {
            queryParam("limit", 2)
            queryParam("cursor", first)
        } When { get("$path/history") } Then {
            statusCode(200)
            body("data.id", contains(juneId.toString()))
            body("pagination.hasNextPage", equalTo(false))
            body("pagination.nextCursor", nullValue())
        }
    }

    @Test
    fun `anonymous caller cannot read the deadline status`() {
        Given { this } When { get("$path/deadline-status") } Then { statusCode(401) }
    }

    /** This boot declares neither a reporting start nor a roster: /breaches refuses, this one answers what it knows. */
    @Test
    @TestSecurity(user = "compliance", roles = ["ROLE_COMPLIANCE"])
    fun `the deadline status names a stored overdue return and what it could not judge`() {
        Given { this } When { get("$path/deadline-status") } Then {
            statusCode(200)
            body("complete", equalTo(false))
            body("breaches.period", contains("2026-07"))
            body("breaches.kind", contains("NOT_SUBMITTED"))
            body("unchecked.reason.unique()", contains("REPORTING_START_NOT_DECLARED"))
            body("unchecked.findAll { it.catalogueId == 'cz-ceu' }", hasSize<Any>(0))
        }
    }

    @Test
    @TestSecurity(user = "auditor", roles = ["ROLE_AUDITOR"])
    fun `filters by status, period and return code`() {
        Given { queryParam("status", "REJECTED,ACKNOWLEDGED") } When { get("$path/history") } Then {
            statusCode(200)
            body("data.id", contains(r1.toString(), juneId.toString()))
        }
        Given {
            queryParam("periodFrom", "2026-07-01")
            queryParam("periodTo", "2026-07-31")
        } When { get("$path/history") } Then {
            body("data.id", contains(r2.toString(), r1.toString()))
        }
        Given { queryParam("returnCode", "NOPE") } When { get("$path/history") } Then {
            body("data", hasSize<Any>(0))
        }
    }

    @Test
    @TestSecurity(user = "auditor", roles = ["ROLE_AUDITOR"])
    fun `malformed filters are refused, never a 500 or an unfiltered page`() {
        Given { queryParam("status", "FILED") } When { get("$path/history") } Then { statusCode(400) }
        Given { queryParam("periodFrom", "July") } When { get("$path/history") } Then { statusCode(400) }
        Given { queryParam("cursor", "garbage") } When { get("$path/history") } Then { statusCode(400) }
        Given { queryParam("limit", 0) } When { get("$path/history") } Then { statusCode(400) }
        Given {
            queryParam("periodFrom", "2026-08-01")
            queryParam("periodTo", "2026-07-01")
        } When { get("$path/history") } Then { statusCode(422) }
    }

    @Test
    @TestSecurity(user = "auditor", roles = ["ROLE_AUDITOR"])
    fun `the correction chain, the timeline and the verifiable artefact`() {
        Given { this } When { get("$path/$r2/revisions") } Then {
            statusCode(200)
            body("revision", contains(1, 2))
            body("status", contains("REJECTED", "ASSEMBLED"))
        }
        Given { this } When { get("$path/$r1/timeline") } Then {
            statusCode(200)
            body("kind", contains("ASSEMBLED", "APPROVED", "SUBMITTED", "REJECTED"))
            body("[3].detail", equalTo("XSD line 3"))
            body("[1].actor", equalTo("checker"))
        }
        val response = Given { this } When { get("$path/$r1/artefact") } Then {
            statusCode(200)
        } Extract { response() }
        val sha = MessageDigest.getInstance("SHA-256").digest(response.asByteArray())
            .joinToString("") { "%02x".format(it) }
        assertThat(sha).isEqualTo(response.header("X-Content-SHA256")).isEqualTo(hash(july, 1))
        assertThat(response.header("Content-Disposition")).contains("PSP10-12-PS_company_2026-07_r1.txt")
        Given { this } When { get("$path/00000000-0000-0000-0000-00000000ffff/timeline") } Then { statusCode(404) }
    }

    private fun hash(period: ReportingPeriod, revision: Int) =
        StatutoryReturn.contentHash("cz-pension-cnb", 1, "PSP10-12-PS", "company", period, revision, values)

    @Suppress("LongParameterList")
    private fun insert(
        id: UUID,
        period: ReportingPeriod,
        revision: Int,
        status: String,
        at: Instant,
        acknowledged: String? = null,
    ) = jdbc { c ->
        val lifecycle = status != "ASSEMBLED"
        c.prepareStatement(
            """insert into statutory_return (id, catalogue_id, catalogue_version, return_code, entity_id, periodicity,
               period_end, revision, status, datapoints_json, content_hash, due_date, assembled_by, assembled_at,
               approved_by, approved_at, attested_hash, submitted_by, submitted_at, submission_reference,
               acknowledged_by, acknowledged_at, acknowledgement)
               values (?, 'cz-pension-cnb', 1, 'PSP10-12-PS', 'company', 'MONTH', ?, ?, ?, '{"total_assets":"10.50"}',
               ?, ?, 'maker', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        ).use { st ->
            val ts = Timestamp.from(at)
            val later = Timestamp.from(at.plusSeconds(60))
            st.setObject(1, id)
            st.setObject(2, period.endDate)
            st.setInt(3, revision)
            st.setString(4, status)
            st.setString(5, hash(period, revision))
            st.setObject(6, period.endDate.plusDays(20))
            st.setTimestamp(7, ts)
            st.setString(8, if (lifecycle) "checker" else null)
            st.setTimestamp(9, if (lifecycle) later else null)
            st.setString(10, if (lifecycle) hash(period, revision) else null)
            st.setString(11, if (lifecycle) "maker" else null)
            st.setTimestamp(12, if (lifecycle) later else null)
            st.setString(13, if (lifecycle) "REF-$revision" else null)
            st.setString(14, acknowledged?.let { "officer" })
            st.setTimestamp(15, acknowledged?.let { later })
            st.setString(16, acknowledged)
            st.executeUpdate()
        }
    }

    private fun <T> jdbc(block: (java.sql.Connection) -> T): T {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use(block)
    }
}
