// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.notNullValue
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The §38d maker-checker step over real HTTP, Flyway and Postgres. The domain tests prove the
 * rules; this proves what they cannot: the route, the status codes, the UPDATE that writes the
 * approval, and the V9 constraints behind it. Rows are checked by plain JDBC, not through the API.
 * OPA is advisory in the test profile, so the 403s come from the roles and the domain rule; the
 * policy has its own tests.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_tax_reporting_approval_it")],
    restrictToAnnotatedClass = true,
)
@QuarkusTestResource(StatutoryReturnMessagingTestResource::class)
@TestProfile(TaxFilingApprovalApiIT.ApprovalProfile::class)
class TaxFilingApprovalApiIT {
    // Force a separate Quarkus boot for this class-scoped database resource.
    class ApprovalProfile : QuarkusTestProfile

    /** The application's own clock: this module's tests may run with a pinned one. */
    @Inject
    lateinit var clock: Clock

    private val path = "/api/v1/tax/filings/2025-08"

    /** Written out, not taken from the domain: period, currency, amount without trailing zeros, counts. */
    private val attestedHash = sha256("2025-08|CZK|1234.5|2|5")

    @BeforeEach
    fun seed() {
        execute("delete from tax_filing")
        execute("delete from tax_observed_remittance")
    }

    @Test
    @TestSecurity(user = "checker", roles = ["ROLE_OPERATOR"])
    fun `a second person approves and only then can the return be filed`() {
        assembledBy("maker")
        file() Then {
            statusCode(409)
            body("code", equalTo("NOT_APPROVED"))
        }
        assertThat(row()["status"]).isEqualTo("ASSEMBLED")

        val before = Instant.now(clock)
        approve() Then {
            statusCode(200)
            body("status", equalTo("APPROVED"))
            body("assembledBy", equalTo("maker"))
            body("approvedBy", equalTo("checker"))
            body("approvedHash", equalTo(attestedHash))
            body("approvedAt", notNullValue())
            body("filedBy", nullValue())
        }
        val approved = row()
        assertThat(approved["status"]).isEqualTo("APPROVED")
        assertThat(approved["assembled_by"]).isEqualTo("maker")
        assertThat(approved["approved_by"]).isEqualTo("checker")
        assertThat(approved["approved_hash"]).isEqualTo(attestedHash)
        assertThat(approved["total_tax_amount"]).isEqualTo("1234.500000")
        assertThat(approved["version"]).isEqualTo("2")
        assertThat(approvedAt()).isBetween(before.minus(1, ChronoUnit.SECONDS), Instant.now(clock))

        file() Then {
            statusCode(200)
            body("status", equalTo("FILED"))
            body("approvedHash", equalTo(attestedHash))
        }
        val filed = row()
        assertThat(filed["status"]).isEqualTo("FILED")
        assertThat(filed["filing_reference"]).isEqualTo("EPO-1")
        assertThat(filed["approved_by"]).isEqualTo("checker")
    }

    @Test
    @TestSecurity(user = "maker", roles = ["ROLE_OPERATOR"])
    fun `the person who assembled the period over HTTP cannot approve it`() {
        execute(
            "insert into tax_filing (id, period_year, period_month, currency) " +
                "values (gen_random_uuid(), 2025, 8, 'CZK')",
        )
        execute(
            "insert into tax_observed_remittance (remittance_id, period_year, period_month, currency, " +
                "total_tax_amount, item_count, due_date, observed_at) values " +
                "(gen_random_uuid(), 2025, 8, 'CZK', 1000, 3, '2025-09-30', now()), " +
                "(gen_random_uuid(), 2025, 8, 'CZK', 234.5, 2, '2025-09-30', now())",
        )
        Given { contentType("application/json") } When { post("$path/assemble") } Then {
            statusCode(200)
            body("assembledBy", equalTo("maker"))
        }

        approve() Then { statusCode(403) }

        assertNotApproved()
    }

    @Test
    @TestSecurity(user = "checker", roles = ["ROLE_OPERATOR"])
    fun `figures changed after the approval cannot be filed`() {
        assembledBy("maker")
        approve() Then { statusCode(200) }
        execute("update tax_filing set total_tax_amount = 1234.51")

        file() Then {
            statusCode(409)
            body("code", equalTo("ATTESTATION_MISMATCH"))
        }

        assertThat(row()["status"]).isEqualTo("APPROVED")
    }

    @Test
    @TestSecurity(user = "checker", roles = ["ROLE_OPERATOR"])
    fun `a second approval and an approval of a missing period are refused`() {
        approve() Then { statusCode(404) }
        assembledBy("maker")
        approve() Then { statusCode(200) }
        approve() Then { statusCode(409) }
    }

    @Test
    @TestSecurity(user = "auditor", roles = ["ROLE_AUDITOR"])
    fun `an auditor cannot approve`() {
        assembledBy("maker")
        approve() Then { statusCode(403) }
        assertNotApproved()
    }

    @Test
    fun `an anonymous caller cannot approve`() {
        assembledBy("maker")
        approve() Then { statusCode(401) }
        assertNotApproved()
    }

    @Test
    fun `the database itself refuses a self-approval and an incomplete approval`() {
        assembledBy("maker")
        assertThatThrownBy {
            execute(
                "update tax_filing set status = 'APPROVED', approved_by = 'maker', approved_at = now(), " +
                    "approved_hash = '$attestedHash'",
            )
        }.isInstanceOf(SQLException::class.java).hasMessageContaining("chk_tax_filing_approver_not_assembler")
        assertThatThrownBy { execute("update tax_filing set status = 'APPROVED', approved_by = 'checker'") }
            .isInstanceOf(SQLException::class.java).hasMessageContaining("chk_tax_filing_approval_complete")
    }

    private fun approve() = Given { contentType("application/json") } When { post("$path/approve") }

    private fun file() = Given {
        contentType("application/json")
        body("""{"reference":"EPO-1"}""")
    } When { post("$path/filed") }

    private fun assembledBy(actor: String) = execute(
        "insert into tax_filing (id, period_year, period_month, status, currency, total_tax_amount, " +
            "remittance_count, item_count, assembled_at, assembled_by, version) values " +
            "(gen_random_uuid(), 2025, 8, 'ASSEMBLED', 'CZK', 1234.5, 2, 5, now(), '$actor', 1)",
    )

    private fun assertNotApproved() {
        val row = row()
        assertThat(row["status"]).isEqualTo("ASSEMBLED")
        assertThat(row["approved_by"]).isNull()
        assertThat(row["approved_hash"]).isNull()
    }

    /** The only filing row, every column as Postgres prints it. */
    private fun row(): Map<String, String?> = jdbc { c ->
        c.createStatement().use { s ->
            s.executeQuery("select * from tax_filing").use { rs ->
                check(rs.next()) { "no tax_filing row" }
                (1..rs.metaData.columnCount).associate { rs.metaData.getColumnName(it) to rs.getString(it) }
            }
        }
    }

    private fun approvedAt(): Instant = jdbc { c ->
        c.createStatement().use { s ->
            s.executeQuery("select approved_at from tax_filing").use { rs ->
                check(rs.next()) { "no tax_filing row" }
                rs.getTimestamp(1).toInstant()
            }
        }
    }

    private fun execute(sql: String) {
        jdbc { c -> c.createStatement().use { it.executeUpdate(sql) } }
    }

    private fun <T> jdbc(block: (Connection) -> T): T {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use(block)
    }

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
