// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.anyOf
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.`is`
import org.junit.jupiter.api.Test
import javax.sql.DataSource

/**
 * End-to-end for the ADR-0404 red-team finding producer: drives POST /api/v1/redteam-findings over
 * real HTTP against an isolated PostgreSQL and asserts the persisted proposal row — the only way to
 * prove the emitter writes a `security-finding` proposal with the metadata the router reads. A
 * mocked repository cannot prove the JSONB `metadata` round-trips, and the fail-closed exposure
 * rule is exactly the behaviour a public repo cannot get wrong.
 */
@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_agent_redteam_it")],
)
class RedteamFindingEmitIT {

    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `emitting a mitigated finding creates a public-issue-routed security-finding proposal`() {
        val id = given()
            .contentType("application/json")
            .body(
                mapOf(
                    "findingId" to "F-mitigated-1",
                    "title" to "Malformed Accept yields pre-auth 500",
                    "rationale" to "Already-public robustness class; no live exploit.",
                    "exposure" to "mitigated",
                    "severity" to "medium",
                    "reproducingTest" to "ContentNegotiationRobustnessIT",
                ),
            )
            .`when`().post("/api/v1/redteam-findings")
            .then()
            .statusCode(201)
            .body("state", `is`("PROPOSED"))
            .body("routingChannel", `is`("public_issue"))
            .extract().path<String>("proposalId")

        val meta = metadata(id)
        assertThat(meta["kind"]).isEqualTo("security-finding")
        assertThat(meta["exposure"]).isEqualTo("mitigated")
        assertThat(meta["severity"]).isEqualTo("medium")
        assertThat(meta["routing_channel"]).isEqualTo("public_issue")
        assertThat(meta["finding_id"]).isEqualTo("F-mitigated-1")
        assertThat(proposedBy(id)).isEqualTo("redteam-router")
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `an unknown exposure fails closed to a private advisory`() {
        val id = given()
            .contentType("application/json")
            .body(
                mapOf(
                    "findingId" to "F-unknown-1",
                    "title" to "Finding with a malformed exposure value",
                    "rationale" to "exposure is garbage; must not reach the public channel",
                    "exposure" to "not-a-real-value",
                ),
            )
            .`when`().post("/api/v1/redteam-findings")
            .then()
            .statusCode(201)
            .body("routingChannel", `is`("private_advisory"))
            .extract().path<String>("proposalId")

        assertThat(metadata(id)["routing_channel"]).isEqualTo("private_advisory")
        assertThat(metadata(id)["exposure"]).isEqualTo("exploitable")
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `a blank findingId is rejected`() {
        given()
            .contentType("application/json")
            .body(mapOf("findingId" to "  ", "title" to "t", "rationale" to "r", "exposure" to "exploitable"))
            .`when`().post("/api/v1/redteam-findings")
            .then()
            .statusCode(400)
    }

    @Test
    fun `emitting without an authenticated role is rejected`() {
        given()
            .contentType("application/json")
            .body(mapOf("findingId" to "F-x", "title" to "t", "rationale" to "r", "exposure" to "mitigated"))
            .`when`().post("/api/v1/redteam-findings")
            .then()
            .statusCode(anyOf(equalTo(401), equalTo(403)))
    }

    private fun metadata(id: String): Map<String, String> = dataSource.connection.use { c ->
        c.prepareStatement("SELECT metadata::text FROM agent_proposal WHERE id = ?::uuid").use { st ->
            st.setString(1, id)
            st.executeQuery().use { rs ->
                rs.next()
                val json = rs.getString(1)
                com.fasterxml.jackson.databind.ObjectMapper().readValue(
                    json,
                    object : com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {},
                )
            }
        }
    }

    private fun proposedBy(id: String): String = dataSource.connection.use { c ->
        c.prepareStatement("SELECT proposed_by FROM agent_proposal WHERE id = ?::uuid").use { st ->
            st.setString(1, id)
            st.executeQuery().use { rs ->
                rs.next()
                rs.getString(1)
            }
        }
    }
}
