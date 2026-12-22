// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.testing.openapi.OpenApiWireValidator
import com.openbank.operationalresilience.application.RecordedRegimeEvaluation
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.infrastructure.persistence.PgRegimeEvaluationStore
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(RegimePostgresTestResource::class, restrictToAnnotatedClass = true)
class RegimeResourceContractIT {
    @Inject
    lateinit var evaluations: PgRegimeEvaluationStore

    @Inject
    lateinit var pool: PgPool

    @BeforeEach
    fun policy() {
        val pdp = mockk<PolicyDecisionPoint>()
        coEvery { pdp.allow(any()) } answers {
            val query = firstArg<com.openbank.libs.authz.AuthzQuery>()
            AuthzDecision(
                allow = query.principal.attributes["person_id"] == "synthetic-staff" &&
                    query.resource?.type == "operationalResilienceEntity" &&
                    query.resource?.id == "allowed-entity" &&
                    query.action in setOf("operationalResilienceRegime.read", "operationalResilienceRegime.publish"),
            )
        }
        QuarkusMock.installMockForType(pdp, PolicyDecisionPoint::class.java)
    }

    @Test
    fun `anonymous HTTP route is authenticated`() {
        given().get(
            "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/${UUID.randomUUID()}",
        )
            .then().statusCode(401)
    }

    @Test
    @TestSecurity(user = "synthetic-staff", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "synthetic-subject"),
            Claim(
                key = "preferred_username",
                value = "synthetic-staff",
            ), Claim(key = "person_id", value = "synthetic-staff"),
        ],
    )
    fun `verified staff can reach scoped read while other entity is forbidden`() {
        val id = UUID.randomUUID()
        runBlocking {
            seedEntityGrant(pool, "synthetic-staff", "allowed-entity")
            evaluations.appendOrFind(
                RecordedRegimeEvaluation(
                    id,
                    EvaluationScope("allowed-entity", "establishment-1", "arrangement-1"),
                    "snapshot-${UUID.randomUUID()}",
                    Instant.parse("2030-01-01T00:00:00Z"),
                    emptyList(),
                ),
                StaffIdentity("synthetic-staff", "synthetic-staff", false),
            )
        }
        val body = given().get(
            "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/$id",
        )
            .then().statusCode(200).extract().asString()
        assertTrue(OpenApiWireValidator().violations(body, "$SPEC_BASE/regime-evaluations/{evaluationId}").isEmpty())
        val listPath = "$BASE/allowed-entity/establishments/establishment-1" +
            "/arrangements/arrangement-1/regime-evaluations"
        val page = given().queryParam("limit", 1).get(listPath).then().statusCode(200).extract().asString()
        assertTrue(OpenApiWireValidator().violations(page, "$SPEC_BASE/regime-evaluations").isEmpty())
        given().queryParam("limit", 101).get(listPath).then().statusCode(400)
        given().get(listPath.replace("allowed-entity", "other-entity")).then().statusCode(403)
        given().get(
            "$BASE/other-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/$id",
        )
            .then().statusCode(403)
        runBlocking {
            pool.preparedQuery(
                "UPDATE resilience_entity_access_grants SET revoked_at=now(),revoked_by='synthetic-revoker' " +
                    "WHERE person_id=$1 AND entity_id=$2",
            ).execute(Tuple.of("synthetic-staff", "allowed-entity")).awaitSuspending()
        }
        given().get(
            "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/$id",
        )
            .then().statusCode(403)
        given().get(listPath).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "synthetic-staff", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"), Claim(key = "sub", value = "synthetic-subject"),
            Claim(
                key = "preferred_username",
                value = "synthetic-staff",
            ), Claim(key = "person_id", value = "synthetic-staff"),
        ],
    )
    fun `null collection members are rejected through HTTP`() {
        runBlocking { seedEntityGrant(pool, "synthetic-staff", "allowed-entity") }
        val root = "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1"
        val pack = """{"id":"p","version":1,"effectiveFrom":"2030-01-01T00:00:00Z", "effectiveUntil":null,
            "payload":{},"contentHash":"x","envelopeHash":"x", "approval":
            {"policyRef":"p","maker":"a","checker":"b","decidedAt":"2030-01-01T00:00:00Z"},
            "approvalPolicy":"p","signature":{"keyId":"k","algorithm":"a","value":"v"},
            "legalSources":[null],"owner":"o"}
        """.trimIndent()
        given().contentType("application/json").body(pack).post("$root/regime-packs").then().statusCode(400)
        val snapshot = """{"snapshot":{"id":"s","scope":{"entityId":"allowed-entity",
            "establishmentId":"establishment-1","arrangementId":"arrangement-1"},
            "asOf":"2030-01-01T00:00:00Z","facts":{"ACTIVITY":null},"candidateRegimes":["test"]},
            "contentHash":"x","signature":{"keyId":"k","algorithm":"a","value":"v"}}
        """.trimIndent()
        given().contentType(
            "application/json",
        ).body(snapshot).post("$root/regime-fact-snapshots").then().statusCode(400)
        val nullCandidate = snapshot.replace(
            "\"facts\":{\"ACTIVITY\":null},\"candidateRegimes\":[\"test\"]",
            "\"facts\":{},\"candidateRegimes\":[null]",
        )
        given().contentType(
            "application/json",
        ).body(nullCandidate).post("$root/regime-fact-snapshots").then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "service-account-untrusted", roles = ["ROLE_COMPLIANCE"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "untrusted"), Claim(key = "sub", value = "machine-id"),
            Claim(
                key = "preferred_username",
                value = "service-account-untrusted",
            ), Claim(key = "person_id", value = "synthetic-staff"),
        ],
    )
    fun `machine token is refused even with staff-looking roles and person claim`() {
        given().get(
            "$BASE/allowed-entity/establishments/establishment-1/arrangements/arrangement-1/regime-evaluations/${UUID.randomUUID()}",
        )
            .then().statusCode(403)
    }

    private companion object {
        const val BASE = "/api/v1/entities"
        const val SPEC_BASE = "/api/v1/entities/{entityId}/establishments/{establishmentId}" +
            "/arrangements/{arrangementId}"
    }
}
