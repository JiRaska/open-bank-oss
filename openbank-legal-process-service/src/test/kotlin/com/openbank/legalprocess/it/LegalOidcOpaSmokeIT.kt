// SPDX-License-Identifier: Apache-2.0
package com.openbank.legalprocess.it

import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.reply.ReplySettings
import com.openbank.legalprocess.reply.sha256Hex
import com.openbank.libs.domain.identifiers.Ids
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

/** No TestSecurity: signed Keycloak JWTs, remote JWKS discovery and the generated enforced OPA bundle. */
@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process_security")],
)
@QuarkusTestResource(LegalOidcTestResource::class, restrictToAnnotatedClass = true)
@QuarkusTestResource(LegalOpaTestResource::class, restrictToAnnotatedClass = true)
@TestProfile(LegalOidcOpaProfile::class)
class LegalOidcOpaSmokeIT {
    @Inject
    internal lateinit var settings: ReplySettings

    @ConfigProperty(name = "openbank.test.oidc.issuer")
    lateinit var issuer: String

    @ConfigProperty(name = "openbank.test.oidc.password")
    lateinit var password: String

    @ConfigProperty(name = "openbank.test.oidc.secret")
    lateinit var secret: String

    @BeforeEach
    fun seedEvidence() {
        settings.evidence.put("evidence/opa.zfo", EVIDENCE_BYTES, LocalDate.now().plusYears(1))
    }

    @Test
    fun `named account M2M can verify while wrong audience and principal are denied`() {
        verification(token("openbank-account"), 200, "UNVERIFIED")
        verification(token("openbank-other"), 403)
        verification(token("openbank-no-audience"), 401)
        verification("not-a-jwt", 401)
        given().get(VERIFY_PATH).then().statusCode(401)
    }

    @Test
    fun `human can reach attestation but a machine with the same role cannot`() {
        val human = given().contentType("application/x-www-form-urlencoded")
            .formParam("grant_type", "password")
            .formParam("client_id", "openbank-admin-ui")
            .formParam("username", "legal-intake-human")
            .formParam("password", password)
            .post("$issuer/protocol/openid-connect/token")
            .then().statusCode(200).extract().path<String>("access_token")
        attest(human, 404)
        attest(token("openbank-account"), 403)
        attest(token("openbank-other"), 403)
    }

    @Test
    fun `enforced policy allows every human case action and rejects every machine case action`() {
        val human = humanToken("legal-officer-human")
        val machine = token("openbank-other")
        val id = UUID.randomUUID()

        given().auth().oauth2(human).get(CASES_PATH).then().statusCode(200)
        given().auth().oauth2(human).get("$CASES_PATH/$id").then().statusCode(404)
        given().auth().oauth2(human).get("$CASES_PATH/$id/timeline").then().statusCode(404)

        val created = given().auth().oauth2(human).contentType("application/json")
            .body(createBody("OPA-CASE"))
            .post(CASES_PATH).then().statusCode(201).extract().jsonPath()
        val caseId = created.getString("caseId")
        val instrumentId = created.getString("instruments[0].instrumentId")
        given().auth().oauth2(human).contentType("application/json")
            .body(mapOf("expectedRevision" to 1, "assignee" to "legal-team"))
            .post("$CASES_PATH/$caseId/assignment").then().statusCode(200)
        given().auth().oauth2(human).contentType("application/json")
            .body("""{"expectedRevision":1,"instrument":${instrumentBody()}}""")
            .post("$CASES_PATH/$caseId/instruments/$instrumentId/revisions").then().statusCode(200)

        given().auth().oauth2(machine).get(CASES_PATH).then().statusCode(403)
        given().auth().oauth2(machine).get("$CASES_PATH/$caseId").then().statusCode(403)
        given().auth().oauth2(machine).contentType("application/json")
            .body(createBody("OPA-MACHINE")).post(CASES_PATH).then().statusCode(403)
        given().auth().oauth2(machine).contentType("application/json")
            .body(mapOf("expectedRevision" to 1, "assignee" to "legal-team"))
            .post("$CASES_PATH/$id/assignment").then().statusCode(403)
        given().auth().oauth2(machine).contentType("application/json")
            .body("""{"expectedRevision":1,"instrument":${instrumentBody()}}""")
            .post("$CASES_PATH/$id/instruments/$id/revisions").then().statusCode(403)
    }

    private fun humanToken(username: String): String = given().contentType("application/x-www-form-urlencoded")
        .formParam("grant_type", "password")
        .formParam("client_id", "openbank-admin-ui")
        .formParam("username", username)
        .formParam("password", password)
        .post("$issuer/protocol/openid-connect/token")
        .then().statusCode(200).extract().path("access_token")

    private fun createBody(reference: String) =
        """{"reference":"$reference","restricted":false,"instrument":${instrumentBody()}}"""

    private fun instrumentBody() =
        """
        {
          "kind":"ENFORCEMENT", "jurisdiction":"CZ", "subjectPartyId":"${Ids.randomId()}",
          "issuedAt":"2026-12-01T08:00:00Z", "servedAt":"2026-12-02T09:00:00Z", "publishedAt":null,
          "triggerAt":"2026-12-02T09:00:00Z", "knownAt":"2026-12-03T10:00:00Z",
          "authorityReference":"EX-2026-1", "evidenceReference":"evidence/opa.zfo",
          "evidenceDigest":"${sha256Hex(EVIDENCE_BYTES)}", "packRevision":"cz-2026.1",
          "reviewData":{"authorityReference":"EX-2026-1","requestedScope":"ACCOUNT_BALANCE"}
        }
        """.trimIndent()

    private fun verification(token: String, status: Int, result: String? = null) {
        val response = given().auth().oauth2(token)
            .queryParam("sourceMessageId", "10000002")
            .queryParam("courtReference", "REF-SECURITY")
            .queryParam("debtorPartyId", UUID.randomUUID())
            .get(VERIFY_PATH).then().statusCode(status)
        if (result != null) response.body("verification", org.hamcrest.Matchers.equalTo(result))
    }

    private fun attest(token: String, status: Int) {
        given().auth().oauth2(token).contentType("application/json")
            .body(mapOf("debtorPartyId" to UUID.randomUUID(), "expectedRevision" to 0))
            .post("/api/v1/legal-inbox/${UUID.randomUUID()}/court-notice-attestation")
            .then().statusCode(status)
    }

    private fun token(client: String): String = given().contentType("application/x-www-form-urlencoded")
        .formParam("grant_type", "client_credentials")
        .formParam("client_id", client)
        .formParam("client_secret", secret)
        .post("$issuer/protocol/openid-connect/token")
        .then().statusCode(200).extract().path("access_token")

    private companion object {
        const val VERIFY_PATH = "/api/v1/internal/court-notice-verification"
        const val CASES_PATH = "/api/v1/legal-cases"
        val EVIDENCE_BYTES = byteArrayOf(1, 2, 3)
    }
}

class LegalOidcOpaProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> = mapOf(
        "quarkus.oidc.enabled" to "true",
        "quarkus.oidc.tenant-enabled" to "true",
        "authz.enforce" to "true",
    )
}
