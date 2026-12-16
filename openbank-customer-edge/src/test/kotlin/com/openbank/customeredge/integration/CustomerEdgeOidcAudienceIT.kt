package com.openbank.customeredge.integration

import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.jose4j.jws.AlgorithmIdentifiers
import org.jose4j.jws.JsonWebSignature
import org.jose4j.jwt.JwtClaims
import org.jose4j.jwt.NumericDate
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Uses Quarkus's real JWT signature and audience validation, with no @TestSecurity token source. */
@QuarkusTest
@TestProfile(CustomerEdgeOidcAudienceIT.RealOidc::class)
class CustomerEdgeOidcAudienceIT {
    class RealOidc : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.oidc.tenant-enabled" to "true",
            "quarkus.oidc.auth-server-url" to "",
            "quarkus.oidc.public-key" to OidcTestKey.publicKeyConfig,
            "quarkus.oidc.token.issuer" to ISSUER,
            "quarkus.oidc.roles.role-claim-path" to "realm_access/roles",
            "quarkus.oidc.application-type" to "service",
            "quarkus.devservices.enabled" to "false",
            "authz.enforce" to "false",
            "quarkus.kafka.devservices.enabled" to "false",
        )
    }

    @Test
    fun `signed customer token with edge audience is accepted`() {
        val response = given().auth().oauth2(token("openbank-edge"))
            .get("/customer/v1/capabilities")
        assertThat(response.statusCode).isEqualTo(200)
    }

    @Test
    fun `signed token for another audience is rejected before customer route`() {
        val response = given().auth().oauth2(token("openbank-account-service"))
            .get("/customer/v1/capabilities")
        assertThat(response.statusCode).isEqualTo(401)
    }

    private fun token(audience: String): String {
        val claims = JwtClaims().apply {
            issuer = ISSUER
            subject = "customer-edge-audience-test"
            setAudience(audience)
            setClaim("realm_access", mapOf("roles" to listOf("ROLE_CUSTOMER")))
            issuedAt = NumericDate.now()
            setExpirationTimeMinutesInTheFuture(5f)
        }
        return JsonWebSignature().apply {
            payload = claims.toJson()
            key = OidcTestKey.pair.private
            algorithmHeaderValue = AlgorithmIdentifiers.RSA_USING_SHA256
        }.compactSerialization
    }

    private companion object {
        const val ISSUER = "https://kc.test.example/realms/openbank-customers"
    }
}

/** The profile and test class use distinct classloaders; persist one generated pair under build/. */
private object OidcTestKey {
    private val dir = Path.of(
        System.getProperty("user.dir"), "build", "customer-edge-oidc-test-keys",
        "worker-" + System.getProperty("org.gradle.test.worker", "local"),
    )

    val pair: KeyPair
        get() {
            Files.createDirectories(dir)
            val publicPath = dir.resolve("test.pub")
            val privatePath = dir.resolve("test.key")
            if (!Files.exists(publicPath) || !Files.exists(privatePath)) {
                val generated = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                Files.write(publicPath, generated.public.encoded)
                Files.write(privatePath, generated.private.encoded)
            }
            val factory = KeyFactory.getInstance("RSA")
            return KeyPair(
                factory.generatePublic(X509EncodedKeySpec(Files.readAllBytes(publicPath))),
                factory.generatePrivate(PKCS8EncodedKeySpec(Files.readAllBytes(privatePath))),
            )
        }

    val publicKeyConfig: String
        get() = Base64.getEncoder().encodeToString(pair.public.encoded)
}
