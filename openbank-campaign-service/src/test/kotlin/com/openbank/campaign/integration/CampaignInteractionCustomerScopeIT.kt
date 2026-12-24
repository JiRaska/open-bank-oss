// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.integration

import com.openbank.campaign.it.CampaignPostgresRedisTestResource
import io.agroal.api.AgroalDataSource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

/**
 * #17843: interaction validation takes the party from CustomerContext. `%test` leaves the
 * production default, so a `@TestSecurity` token with no `azp` is customer-acting. Omitting the
 * header is refused, a stranger header cannot read another party's reference, and the owner
 * header still validates.
 */
@QuarkusTest
@QuarkusTestResource(CampaignRestContractIT.NoBrokerNoWorkerResource::class)
@QuarkusTestResource(CampaignPostgresRedisTestResource::class)
class CampaignInteractionCustomerScopeIT {

    @Inject
    lateinit var dataSource: AgroalDataSource

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_API"])
    fun `a caller without the party header cannot validate an interaction`() {
        val owner = UUID.randomUUID()
        val interactionRef = seed(owner)

        given().get("/api/v1/campaigns/interactions/$interactionRef").then().statusCode(HTTP_BAD_REQUEST)
        given().get("/api/v1/campaigns/interactions/$interactionRef/attribution").then().statusCode(HTTP_BAD_REQUEST)
        given().header(PARTY_HEADER, UUID.randomUUID().toString())
            .get("/api/v1/campaigns/interactions/$interactionRef")
            .then().statusCode(HTTP_NOT_FOUND)
        given().header(PARTY_HEADER, owner.toString())
            .get("/api/v1/campaigns/interactions/$interactionRef")
            .then().statusCode(HTTP_NO_CONTENT)
    }

    private fun seed(partyId: UUID): UUID {
        val campaignId = UUID.randomUUID()
        val interactionRef = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO campaigns (
                    id, name, goal, product_kind, segment_name, segment_version, steps_json,
                    holdout_percent, state, created_by, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, campaignId)
                statement.setString(2, "interaction scope fixture")
                statement.setString(3, "prove customer scope")
                statement.setString(4, "NONE")
                statement.setString(5, "actives")
                statement.setInt(6, 1)
                statement.setString(7, FIXTURE_STEPS_JSON)
                statement.setInt(8, 0)
                statement.setString(9, "ACTIVE")
                statement.setString(10, "fixture")
                statement.setObject(11, OffsetDateTime.now())
                statement.setObject(12, OffsetDateTime.now())
                statement.executeUpdate()
            }
            connection.prepareStatement(
                """
                INSERT INTO send_log (id, campaign_id, party_id, step_order, outcome, occurred_at, delivery_status, channel)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, interactionRef)
                statement.setObject(2, campaignId)
                statement.setObject(3, partyId)
                statement.setInt(4, 0)
                statement.setString(5, "SENT")
                statement.setObject(6, OffsetDateTime.now())
                statement.setString(7, "PENDING")
                statement.setString(8, "PUSH")
                statement.executeUpdate()
            }
        }
        return interactionRef
    }

    private companion object {
        const val PARTY_HEADER = "X-Customer-Party-Id"
        const val HTTP_NO_CONTENT = 204
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_NOT_FOUND = 404
        const val FIXTURE_STEPS_JSON =
            "[{\"order\":1,\"template\":\"MARKETING_PRODUCT_OFFER\",\"channel\":\"EMAIL\"," +
                "\"variables\":{\"offerTitle\":\"T\",\"offerText\":\"X\",\"ctaText\":\"Go\"},\"delaySeconds\":0}]"
    }
}
