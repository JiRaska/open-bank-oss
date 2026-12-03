// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.integration

import com.openbank.campaign.it.CampaignPostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The authentication gate on campaign-service's HTTP surface, driven over real HTTP.
 *
 * WHY THIS EXISTS: every campaign REST resource except [CampaignInteractionResource] carried
 * `@Authorize` and no `@RolesAllowed`, so a request with no bearer at all reached the OPA
 * interceptor as an ANONYMOUS principal. Whether it was refused depended entirely on
 * `AUTHZ_ENFORCE`: a pod running advisory (the deployed sandbox value, and any environment that
 * flips it off) answered **200** to an anonymous `GET /api/v1/campaigns`, returning real campaign,
 * segment, audience, enrolment and send-log data, and let anonymous reach the lifecycle mutations.
 * Authentication must not be a property of the policy toggle — same defect class as
 * consent-service's `SuppressionResource` (#12544).
 *
 * `%test` runs with `authz.enforce: false` (advisory), which is deliberate here: every 401 below is
 * produced by `@RolesAllowed` alone, with no help from the PDP. There is no class-level
 * `@TestSecurity`, so the un-annotated cases arrive genuinely unauthenticated. Remove the
 * class-level `@RolesAllowed` and the no-bearer cases drop back to 200; remove the per-method
 * write narrowing and `auditor cannot activate` drops from 403 to proceeding.
 */
@QuarkusTest
@QuarkusTestResource(CampaignAuthenticationIT.NoBrokerNoWorkerResource::class)
@QuarkusTestResource(CampaignPostgresRedisTestResource::class)
class CampaignAuthenticationIT {

    class NoBrokerNoWorkerResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> {
            val props = InMemoryConnector.switchOutgoingChannelsToInMemory("notification-requests-out").toMutableMap()
            props.putAll(InMemoryConnector.switchIncomingChannelsToInMemory("consent-events-in"))
            props["campaign.worker.enabled"] = "false"
            props["openbank.campaign.worker.enabled"] = "false"
            props["openbank.temporal.enabled"] = "false"
            return props
        }

        override fun stop() = InMemoryConnector.clear()
    }

    private val createBody =
        """{"name":"auth-it","goal":"auth gate","productKind":"NONE","segmentRef":{"name":"actives","version":1},"steps":[]}"""

    @Test
    fun `listing campaigns without a bearer is 401`() {
        When { get("/api/v1/campaigns") } Then { statusCode(401) }
    }

    @Test
    fun `listing segments without a bearer is 401`() {
        When { get("/api/v1/segments") } Then { statusCode(401) }
    }

    @Test
    fun `listing audiences without a bearer is 401`() {
        When { get("/api/v1/audiences") } Then { statusCode(401) }
    }

    @Test
    fun `campaign planning without a bearer is 401`() {
        When { get("/api/v1/campaigns/planning") } Then { statusCode(401) }
    }

    @Test
    fun `creating a campaign without a bearer is 401`() {
        Given {
            contentType("application/json")
            body(createBody)
        } When {
            post("/api/v1/campaigns")
        } Then {
            statusCode(401)
        }
    }

    @Test
    fun `pausing a campaign without a bearer is 401`() {
        When { post("/api/v1/campaigns/${UUID.randomUUID()}/pause") } Then { statusCode(401) }
    }

    @Test
    fun `activating a campaign without a bearer is 401`() {
        When { post("/api/v1/campaigns/${UUID.randomUUID()}/activate") } Then { statusCode(401) }
    }

    @Test
    @TestSecurity(user = "operator@openbank.test", roles = ["ROLE_OPERATOR"])
    fun `an operator may list campaigns`() {
        When { get("/api/v1/campaigns") } Then { statusCode(200) }
    }

    @Test
    @TestSecurity(user = "auditor@openbank.test", roles = ["ROLE_AUDITOR"])
    fun `an auditor may read campaigns`() {
        When { get("/api/v1/campaigns") } Then { statusCode(200) }
    }

    @Test
    fun `anonymous cannot start a bulk run`() {
        When { post("/api/v1/campaigns/${UUID.randomUUID()}/bulk-runs") } Then { statusCode(401) }
    }

    @Test
    fun `anonymous cannot resume a bulk run`() {
        When { post("/api/v1/campaigns/${UUID.randomUUID()}/bulk-runs/${UUID.randomUUID()}/resume") } Then {
            statusCode(401)
        }
    }

    @Test
    fun `anonymous cannot list bulk runs`() {
        When { get("/api/v1/campaigns/${UUID.randomUUID()}/bulk-runs") } Then { statusCode(401) }
    }

    @Test
    fun `anonymous cannot read the template catalog`() {
        When { get("/api/v1/campaigns/templates") } Then { statusCode(401) }
    }

    @Test
    @TestSecurity(user = "auditor@openbank.test", roles = ["ROLE_AUDITOR"])
    fun `an auditor may not start a bulk run`() {
        When { post("/api/v1/campaigns/${UUID.randomUUID()}/bulk-runs") } Then { statusCode(403) }
    }

    @Test
    @TestSecurity(user = "auditor@openbank.test", roles = ["ROLE_AUDITOR"])
    fun `an auditor may not activate a campaign`() {
        When { post("/api/v1/campaigns/${UUID.randomUUID()}/activate") } Then { statusCode(403) }
    }
}
