// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.integration

import com.openbank.fraud.it.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(PostgresRedisTestResource::class)
@TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
class FraudMcpShadowSummaryIT {

    @Test
    fun `summary is bounded aggregation and excludes synthetic rows`() {
        val before = summary().extract().jsonPath()
        val beforeTotal = before.getInt("total")
        val beforeVerdict = before.getMap<String, Int>("byVerdict")
        val beforeReason = before.getMap<String, Int>("byReason")
        val beforeModelVersion = before.getMap<String, Int>("byModelVersion")
        val synthetic = UUID.randomUUID()
        val real = UUID.randomUUID()
        insert(synthetic, synthetic = true, verdict = "DECLINE", reason = "NEW_PAYEE")

        summary().statusCode(200).body("total", equalTo(beforeTotal))

        insert(real, synthetic = false, verdict = "CHALLENGE", reason = "HASTY_APPROVAL")
        insert(
            UUID.randomUUID(),
            synthetic = false,
            verdict = "DECLINE",
            reason = "PROPOSAL_BURST",
            modelVersion = "mcp-channel-rules-v2",
        )
        val result = summary().statusCode(200)
            .body("total", equalTo(beforeTotal + 2))
            .body("byVerdict.CHALLENGE", equalTo((beforeVerdict["CHALLENGE"] ?: 0) + 1))
            .body("byVerdict.DECLINE", equalTo((beforeVerdict["DECLINE"] ?: 0) + 1))
            .body("byReason.HASTY_APPROVAL", equalTo((beforeReason["HASTY_APPROVAL"] ?: 0) + 1))
            .body("byReason.PROPOSAL_BURST", equalTo((beforeReason["PROPOSAL_BURST"] ?: 0) + 1))
            .body(
                "byModelVersion.mcp-channel-rules-v1",
                equalTo((beforeModelVersion["mcp-channel-rules-v1"] ?: 0) + 1),
            )
            .body(
                "byModelVersion.mcp-channel-rules-v2",
                equalTo((beforeModelVersion["mcp-channel-rules-v2"] ?: 0) + 1),
            )
            .extract().asString()

        assertThat(result).doesNotContain(real.toString()).doesNotContain("accountId").doesNotContain("amount")
    }

    @Test
    fun `summary window is restricted to one hour through ninety days`() {
        given().queryParam("windowHours", 0).get(SUMMARY).then().statusCode(400)
        given().queryParam("windowHours", 2161).get(SUMMARY).then().statusCode(400)
        given().queryParam("windowHours", 1).get(SUMMARY).then().statusCode(200)
        given().queryParam("windowHours", 2160).get(SUMMARY).then().statusCode(200)
    }

    private fun summary() = given().queryParam("windowHours", 24).get(SUMMARY).then()

    private fun insert(
        id: UUID,
        synthetic: Boolean,
        verdict: String,
        reason: String,
        modelVersion: String = "mcp-channel-rules-v1",
    ) {
        jdbc().use { connection ->
            connection.prepareStatement(
                """
                insert into fraud_scores (
                    id, score_id, amount, currency, rail, account_id, verdict, score, reasons_json, rule_version,
                    created_at, origin, origin_client_id, proposal_age_seconds, synthetic, mcp_new_payee,
                    mcp_shadow_verdict, mcp_shadow_score, mcp_shadow_reasons_json, mcp_shadow_model_version
                ) values (nextval('fraud_scores_seq'), ?, 12.00, 'EUR', 'SEPA', ?, 'ALLOW', 0,
                    '["baseline-allow"]', 'v4', now(), 'MCP_CLIENT_PROPOSAL', 'client-a', 5, ?, true, ?, 40, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, id)
                statement.setObject(2, UUID.randomUUID())
                statement.setBoolean(3, synthetic)
                statement.setString(4, verdict)
                statement.setString(5, "[\"$reason\"]")
                statement.setString(6, modelVersion)
                statement.executeUpdate()
            }
        }
    }

    private fun jdbc() = DriverManager.getConnection(
        ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java),
        "openbank",
        "openbank_secret",
    )

    private companion object {
        const val SUMMARY = "/api/v1/fraud/mcp-proposals/shadow-summary"
    }
}
