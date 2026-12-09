// SPDX-License-Identifier: Apache-2.0
package com.openbank.legalprocess.it

import com.openbank.legalprocess.LegalInboxDatabase
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Test
import java.util.Base64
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
    @ConfigProperty(name = "openbank.test.oidc.issuer")
    lateinit var issuer: String

    @ConfigProperty(name = "openbank.test.oidc.password")
    lateinit var password: String

    @ConfigProperty(name = "openbank.test.oidc.secret")
    lateinit var secret: String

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
        println("HUMAN_CLAIMS=" + String(Base64.getUrlDecoder().decode(human.split('.')[1])))
        attest(human, 404)
        attest(token("openbank-account"), 403)
        attest(token("openbank-other"), 403)
    }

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
    }
}

class LegalOidcOpaProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> = mapOf(
        "quarkus.oidc.enabled" to "true",
        "quarkus.oidc.tenant-enabled" to "true",
        "authz.enforce" to "true",
    )
}
