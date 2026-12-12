// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.integration

import com.openbank.agent.application.ProposalService
import com.openbank.agent.domain.proposal.RoutedFinding
import com.openbank.agent.infrastructure.client.GithubRepositoryDispatchAdapter
import com.openbank.libs.testing.containers.PostgresTestResource
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.anyOf
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.`is`
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Drives POST /api/v1/redteam-findings/{id}/route over real HTTP (ADR-0404 hand-off). The outbound
 * router port is mocked (a live `repository_dispatch` needs a real GitHub token), so this proves the
 * guard order and the mapping to status codes — including the fail-closed 503 when routing reports
 * not-configured — and that the payload carries the finding id. The adapter's own transport is
 * covered by GithubRepositoryDispatchAdapterTest.
 */
@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_agent_route_it")],
)
class RouteApprovedFindingIT {

    @Inject
    lateinit var service: ProposalService

    private fun securityFinding(): UUID {
        val p = service.create(
            title = "finding to route",
            rationale = "r",
            suggestedAction = "a",
            proposedBy = "redteam-router",
            modelId = null,
            correlationId = null,
            metadata = mapOf(
                "kind" to "security-finding",
                "finding_id" to "F-route-1",
                "exposure" to "exploitable",
                "severity" to "high",
            ),
        )
        return p.id
    }

    private fun approve(id: UUID) {
        service.decide(id, approve = true, decidedBy = "operator", reason = "verified")
    }

    // Mock the concrete adapter bean (installMockForType resolves by the bean's own class, not the
    // port interface), so the RouteApprovedFindingService's port injection receives this mock.
    private fun mockRouter(result: Boolean): CapturingSlot<RoutedFinding> {
        val captured = slot<RoutedFinding>()
        val mock = mockk<GithubRepositoryDispatchAdapter>()
        every { mock.dispatch(capture(captured)) } returns result
        QuarkusMock.installMockForType(mock, GithubRepositoryDispatchAdapter::class.java)
        return captured
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `routing an accepted finding dispatches and returns routed`() {
        val captured = mockRouter(result = true)
        val id = securityFinding()
        approve(id)

        given()
            .`when`().post("/api/v1/redteam-findings/$id/route")
            .then()
            .statusCode(200)
            .body("status", `is`("routed"))

        assertThat(captured.isCaptured).isTrue()
        assertThat(captured.captured.findingId).isEqualTo("F-route-1")
        assertThat(captured.captured.proposalId).isEqualTo(id.toString())
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `not-configured routing fails closed with 503`() {
        mockRouter(result = false)
        val id = securityFinding()
        approve(id)

        given()
            .`when`().post("/api/v1/redteam-findings/$id/route")
            .then()
            .statusCode(503)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `a not-yet-accepted finding is 409`() {
        mockRouter(result = true)
        val id = securityFinding() // left PROPOSED

        given()
            .`when`().post("/api/v1/redteam-findings/$id/route")
            .then()
            .statusCode(409)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `an approved non-finding proposal is 409`() {
        mockRouter(result = true)
        val p = service.create("ordinary", "r", "a", "some-agent", null, null)
        approve(p.id)

        given()
            .`when`().post("/api/v1/redteam-findings/${p.id}/route")
            .then()
            .statusCode(409)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `an unknown proposal is 404`() {
        mockRouter(result = true)
        given()
            .`when`().post("/api/v1/redteam-findings/${UUID.randomUUID()}/route")
            .then()
            .statusCode(404)
    }

    @Test
    fun `routing without an authenticated role is rejected`() {
        given()
            .`when`().post("/api/v1/redteam-findings/${UUID.randomUUID()}/route")
            .then()
            .statusCode(anyOf(equalTo(401), equalTo(403)))
    }
}
