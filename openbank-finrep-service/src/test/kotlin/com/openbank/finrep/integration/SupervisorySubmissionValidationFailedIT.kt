// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasItem
import org.hamcrest.Matchers.not
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import java.sql.DriverManager

/**
 * A preflight block during `package` still answers 409 PREFLIGHT_BLOCKED, but the attempt is now
 * COMMITTED as VALIDATION_FAILED with the failed rules. The JDBC read is the proof the record
 * survived the error response: a write rolled back by the thrown exception would leave DRAFT.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class SupervisorySubmissionValidationFailedIT {
    private val path = "/api/v1/finrep/submissions"

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `a blocked package is committed as VALIDATION_FAILED and can be packaged again once fixed`() {
        SubmissionDoubles.install(setOf("F01.03"))
        val id: String = Given {
            contentType("application/json")
            body("""{"templateId":"F01.03","referencePeriod":"2026-09-30","revision":1}""")
        } When { post(path) } Then { statusCode(201) } Extract { path("id") }

        Given { this } When { post("$path/$id/package") } Then {
            statusCode(409)
            body("code", equalTo("PREFLIGHT_BLOCKED"))
            body("message", containsString(id))
            body("message", containsString("INCOMPLETE_OFFICIAL_MAPPING"))
        }

        jdbc { conn ->
            conn.prepareStatement(
                "select state, validation_failures, validation_failed_by, validation_failed_at, package_hash " +
                    "from finrep_submission where id = ?::uuid",
            ).use { st ->
                st.setString(1, id)
                st.executeQuery().use { rs ->
                    assertThat(rs.next()).isTrue()
                    assertThat(rs.getString(1)).isEqualTo("VALIDATION_FAILED")
                    assertThat(rs.getString(2))
                        .contains("\"ruleId\":\"INCOMPLETE_OFFICIAL_MAPPING\"")
                        .contains("\"message\":\"gap\"")
                    assertThat(rs.getString(3)).isEqualTo("operator")
                    assertThat(rs.getTimestamp(4)).isNotNull()
                    assertThat(rs.getString(5)).isNull()
                }
            }
        }

        Given { this } When { get("$path/$id") } Then {
            body("state", equalTo("VALIDATION_FAILED"))
            body("validationFailures[0].ruleId", equalTo("INCOMPLETE_OFFICIAL_MAPPING"))
            body("validationFailedBy", equalTo("operator"))
        }
        Given { queryParam("state", "VALIDATION_FAILED") } When { get("$path/history") } Then {
            statusCode(200)
            body("data.id", hasItem(id))
        }
        Given { this } When { get("$path/$id/timeline") } Then {
            body("kind", hasItem("VALIDATION_FAILED"))
            body("find { it.kind == 'VALIDATION_FAILED' }.detail", containsString("INCOMPLETE_OFFICIAL_MAPPING"))
        }
        // Not packaged: submit is refused exactly as for a DRAFT.
        Given { this } When { post("$path/$id/submit") } Then {
            statusCode(409)
            body("code", equalTo("NOT_PACKAGED"))
        }

        // The data is fixed: the same revision packages; the failure stays in the trail.
        SubmissionDoubles.install()
        Given { this } When { post("$path/$id/package") } Then {
            statusCode(200)
            body("state", equalTo("PACKAGED"))
            body("packageHash", not(nullValue()))
            body("validationFailures[0].ruleId", equalTo("INCOMPLETE_OFFICIAL_MAPPING"))
        }
        Given { this } When { get("$path/$id/timeline") } Then {
            body("kind", hasItem("VALIDATION_FAILED"))
            body("kind", hasItem("PACKAGED"))
        }
    }

    private fun jdbc(block: (java.sql.Connection) -> Unit) {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use(block)
    }
}
