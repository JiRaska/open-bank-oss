// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.integration

import com.openbank.agent.application.ProposalService
import com.openbank.agent.application.port.`in`.RouteApprovedFindingUseCase
import com.openbank.agent.domain.proposal.RouteOutcome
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
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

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

    @Inject
    lateinit var router: RouteApprovedFindingUseCase

    @Inject
    lateinit var dataSource: DataSource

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

    private fun runConcurrently(id: UUID, callers: Int): List<RouteOutcome> {
        val pool = Executors.newFixedThreadPool(callers)
        try {
            val start = CountDownLatch(1)
            val futures = (1..callers).map {
                pool.submit<RouteOutcome> {
                    start.await()
                    router.route(id)
                }
            }
            start.countDown()
            return futures.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun plantClaim(id: UUID, at: Instant) {
        dataSource.connection.use { c ->
            c.prepareStatement(
                "UPDATE agent_proposal SET metadata = metadata || jsonb_build_object('routing_claimed_at', ?::text) WHERE id = ?",
            ).use { ps ->
                ps.setString(1, at.toString())
                ps.setObject(2, id)
                ps.executeUpdate()
            }
        }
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
    fun `a repeat route call is 409 and does not dispatch twice`() {
        val dispatches = AtomicInteger()
        val mock = mockk<GithubRepositoryDispatchAdapter>()
        every { mock.dispatch(any()) } answers {
            dispatches.incrementAndGet()
            true
        }
        QuarkusMock.installMockForType(mock, GithubRepositoryDispatchAdapter::class.java)
        val id = securityFinding()
        approve(id)

        given().`when`().post("/api/v1/redteam-findings/$id/route").then().statusCode(200)
        given().`when`().post("/api/v1/redteam-findings/$id/route").then().statusCode(409)

        assertThat(dispatches.get()).isEqualTo(1)
        assertThat(service.get(id)!!.metadata).containsKey("routed_at")
        // The marker merge must not clobber the metadata the router reads.
        assertThat(service.get(id)!!.metadata).containsEntry("finding_id", "F-route-1")
    }

    @Test
    fun `two concurrent route calls dispatch exactly once`() {
        val dispatches = AtomicInteger()
        val mock = mockk<GithubRepositoryDispatchAdapter>()
        every { mock.dispatch(any()) } answers {
            dispatches.incrementAndGet()
            Thread.sleep(DISPATCH_MILLIS) // widen the window in which both callers are in flight
            true
        }
        QuarkusMock.installMockForType(mock, GithubRepositoryDispatchAdapter::class.java)
        val id = securityFinding()
        approve(id)

        val outcomes = runConcurrently(id, callers = 2)

        assertThat(dispatches.get()).isEqualTo(1)
        assertThat(outcomes).containsExactlyInAnyOrder(RouteOutcome.ROUTED, RouteOutcome.ALREADY_ROUTED)
        assertThat(service.get(id)!!.metadata).containsKey("routed_at")
    }

    @Test
    fun `a stale routing claim from a crashed caller is reclaimable`() {
        val dispatches = AtomicInteger()
        val mock = mockk<GithubRepositoryDispatchAdapter>()
        every { mock.dispatch(any()) } answers {
            dispatches.incrementAndGet()
            true
        }
        QuarkusMock.installMockForType(mock, GithubRepositoryDispatchAdapter::class.java)
        val id = securityFinding()
        approve(id)

        plantClaim(id, Instant.now().minusSeconds(3600)) // dead claim, long past the stale window
        assertThat(router.route(id)).isEqualTo(RouteOutcome.ROUTED)
        assertThat(dispatches.get()).isEqualTo(1)

        val fresh = securityFinding()
        approve(fresh)
        plantClaim(fresh, Instant.now()) // live claim: another caller is mid-dispatch
        assertThat(router.route(fresh)).isEqualTo(RouteOutcome.ALREADY_ROUTED)
        assertThat(dispatches.get()).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `a failed dispatch leaves the finding retryable`() {
        val outcomes = ArrayDeque(listOf(false, true))
        val mock = mockk<GithubRepositoryDispatchAdapter>()
        every { mock.dispatch(any()) } answers { outcomes.removeFirst() }
        QuarkusMock.installMockForType(mock, GithubRepositoryDispatchAdapter::class.java)
        val id = securityFinding()
        approve(id)

        given().`when`().post("/api/v1/redteam-findings/$id/route").then().statusCode(503)
        assertThat(service.get(id)!!.metadata).doesNotContainKey("routed_at")
        given().`when`().post("/api/v1/redteam-findings/$id/route").then().statusCode(200)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `an operator who emits a finding cannot approve it`() {
        val id = given()
            .contentType("application/json")
            .body(mapOf("findingId" to "F-sod-1", "title" to "t", "rationale" to "r", "exposure" to "exploitable"))
            .`when`().post("/api/v1/redteam-findings")
            .then().statusCode(201)
            .extract().path<String>("proposalId")
        assertThat(service.get(UUID.fromString(id))!!.metadata).containsEntry("emitted_by", "operator")

        given()
            .contentType("application/json")
            .body(mapOf("approve" to true))
            .`when`().post("/api/v1/proposals/$id/decision")
            .then().statusCode(409)
        assertThat(service.get(UUID.fromString(id))!!.state.name).isEqualTo("PROPOSED")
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

    private companion object {
        const val DISPATCH_MILLIS = 400L
        const val TIMEOUT_SECONDS = 30L
    }
}
