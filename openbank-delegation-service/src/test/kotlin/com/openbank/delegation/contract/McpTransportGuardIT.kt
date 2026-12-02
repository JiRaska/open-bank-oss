// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import com.openbank.delegation.contract.McpClientGrantProviderFixture.Companion.CLIENT
import com.openbank.delegation.contract.McpClientGrantProviderFixture.Companion.GRANT
import com.openbank.delegation.contract.McpClientGrantProviderFixture.Companion.JKT
import com.openbank.delegation.contract.McpClientGrantProviderFixture.Companion.PARTY
import com.openbank.delegation.integration.SpendReservationOutboxWriteIT
import com.openbank.delegation.it.PostgresTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.config.SSLConfig
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.Base64

/**
 * ADR-0383 D3: MCP-only operations are served only to the pinned mcp-service mTLS identity
 * ([com.openbank.delegation.infrastructure.rest.McpTransportGuard]). Over a REAL TLS listener with
 * client auth `request` (production shape), the same authenticated mcp-service call is:
 * admitted with the pinned certificate; refused 403 with a trusted certificate carrying another
 * SAN, with no certificate, and over plain HTTP. A route NOT marked MCP-only stays reachable
 * without a certificate, which is what keeps balance-service and customer-edge working on 8443.
 */
@QuarkusTest
@TestProfile(McpTransportGuardIT.EnforcedTransport::class)
@QuarkusTestResource(SpendReservationOutboxWriteIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class McpTransportGuardIT {

    /** The resolver double plus a TLS listener (client auth REQUEST) and enforcement on. */
    class EnforcedTransport : QuarkusTestProfile {
        override fun getEnabledAlternatives(): Set<Class<*>> =
            setOf(McpClientGrantProviderFixture.FakeResolver::class.java)

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> =
            listOf(QuarkusTestProfile.TestResourceEntry(Material::class.java))

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.delegation.mcp-transport.mode" to "enforce",
            "openbank.delegation.mcp-transport.caller-identity" to PINNED_SAN,
            "quarkus.http.ssl.client-auth" to "request",
            "quarkus.http.insecure-requests" to "enabled",
            "quarkus.http.ssl.protocols" to "TLSv1.3",
            "quarkus.http.test-ssl-port" to "0",
            // Production's listener-parity rule: the certificate is never an authenticated principal.
            "quarkus.http.auth.permission.api-bearer-only.paths" to "/api/*",
            "quarkus.http.auth.permission.api-bearer-only.policy" to "permit",
            "quarkus.http.auth.permission.api-bearer-only.auth-mechanism" to "bearer",
        ).flatMap { (k, v) -> listOf(k to v, "%test.$k" to v) }.toMap()
    }

    /** Ephemeral key material in a temp dir; paths travel by system property (separate classloader). */
    class Material : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> {
            val dir = Files.createTempDirectory("mcp-transport-")
            generate(dir, "server", "dns:localhost,ip:127.0.0.1")
            generate(dir, "pinned", "dns:$PINNED_SAN")
            generate(dir, "other", "dns:other-workload.delegation.test")
            listOf("server", "pinned", "other").forEach { pem(dir, it) }
            System.setProperty(DIR, dir.toString())
            return mapOf(
                "quarkus.http.ssl.certificate.files" to dir.resolve("server.crt").toString(),
                "quarkus.http.ssl.certificate.key-files" to dir.resolve("server.key").toString(),
                // Both client certificates are TRUSTED: the SAN pin, not the chain, must separate them.
                "quarkus.http.ssl.certificate.trust-store-files" to
                    "${dir.resolve("pinned.crt")},${dir.resolve("other.crt")}",
            ).flatMap { (k, v) -> listOf(k to v, "%test.$k" to v) }.toMap()
        }

        override fun stop() {
            System.getProperty(DIR)?.let { d -> Path.of(d).toFile().deleteRecursively() }
        }
    }

    @Inject
    lateinit var meters: MeterRegistry

    @ConfigProperty(name = "quarkus.http.test-ssl-port")
    lateinit var sslPort: String

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var plainPort: String

    private fun refused(reason: String): Double = meters.get("openbank.delegation.mcp.transport.refused")
        .tags("reason", reason, "decision", "refused").counter().count()

    private fun tls(cert: String?): RequestSpecification {
        val dir = Path.of(System.getProperty(DIR))
        var ssl = SSLConfig.sslConfig().relaxedHTTPSValidation("TLSv1.3")
        if (cert != null) ssl = ssl.keyStore(dir.resolve("$cert.p12").toFile(), PASSWORD)
        return given().baseUri("https://localhost").port(sslPort.toInt())
            .config(io.restassured.RestAssured.config().sslConfig(ssl))
    }

    private fun resolve(spec: RequestSpecification) = spec.contentType(ContentType.JSON)
        .body(mapOf("grantorPartyId" to PARTY.toString(), "clientId" to CLIENT, "keyThumbprint" to JKT))
        .post("/api/v1/delegations/mcp-client/resolve")
        .then()

    @Test
    @TestSecurity(user = "service-account-openbank-mcp", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "6a8f2c1e-0b4d-4e7a-9c3f-1d2e3f4a5b6c"),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = "service-account-openbank-mcp"),
        ],
    )
    fun `the pinned mcp-service certificate is admitted`() {
        val before = REASONS.sumOf { refused(it) }
        resolve(tls("pinned")).statusCode(200)
        assertThat(REASONS.sumOf { refused(it) }).isEqualTo(before)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-mcp", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "6a8f2c1e-0b4d-4e7a-9c3f-1d2e3f4a5b6c"),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = "service-account-openbank-mcp"),
        ],
    )
    fun `a trusted certificate with another SAN is refused 403`() {
        val before = refused("identity_mismatch")
        resolve(tls("other")).statusCode(403).body("code", equalTo("MCP_TRANSPORT_REFUSED"))
        assertThat(refused("identity_mismatch")).isEqualTo(before + 1)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-mcp", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "6a8f2c1e-0b4d-4e7a-9c3f-1d2e3f4a5b6c"),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = "service-account-openbank-mcp"),
        ],
    )
    fun `TLS without a client certificate is refused 403`() {
        val before = refused("no_certificate")
        resolve(tls(null)).statusCode(403).body("code", equalTo("MCP_TRANSPORT_REFUSED"))
        assertThat(refused("no_certificate")).isEqualTo(before + 1)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-mcp", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "6a8f2c1e-0b4d-4e7a-9c3f-1d2e3f4a5b6c"),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = "service-account-openbank-mcp"),
        ],
    )
    fun `plain HTTP is refused 403 even for the authenticated mcp-service principal`() {
        val before = refused("plaintext")
        resolve(given().port(plainPort.toInt())).statusCode(403).body("code", equalTo("MCP_TRANSPORT_REFUSED"))
        assertThat(refused("plaintext")).isEqualTo(before + 1)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-mcp", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "6a8f2c1e-0b4d-4e7a-9c3f-1d2e3f4a5b6c"),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = "service-account-openbank-mcp"),
        ],
    )
    fun `the hosted proposal status route is MCP-only too`() {
        tls(null).get("/api/v1/payment-proposals/hosted/{id}/status", GRANT)
            .then().statusCode(403).body("code", equalTo("MCP_TRANSPORT_REFUSED"))
    }

    @Test
    fun `a route not marked MCP-only stays reachable over TLS without a client certificate`() {
        // Unauthenticated, so the route answers 401 — the point is that the guard did not answer 403.
        tls(null).contentType(ContentType.JSON).body("{}")
            .post("/api/v1/delegations/mcp-client/check-balance-grant")
            .then().statusCode(401)
    }

    internal companion object {
        const val PINNED_SAN = "mcp-delegation-client.platform.test"
        const val DIR = "openbank.test.mcp-transport.dir"
        const val PASSWORD = "changeit-ephemeral"
        const val LINE = 64
        val REASONS = listOf("plaintext", "no_certificate", "identity_mismatch")

        fun generate(dir: Path, alias: String, san: String) {
            val process = ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=$alias", "-ext", "SAN=$san", "-validity", "1", "-storetype", "PKCS12",
                "-keystore", dir.resolve("$alias.p12").toString(), "-storepass", PASSWORD, "-noprompt",
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0) { "keytool failed: $output" }
        }

        fun pem(dir: Path, alias: String) {
            val store = KeyStore.getInstance("PKCS12")
            Files.newInputStream(dir.resolve("$alias.p12")).use { store.load(it, PASSWORD.toCharArray()) }
            write(dir.resolve("$alias.crt"), "CERTIFICATE", store.getCertificate(alias).encoded)
            write(dir.resolve("$alias.key"), "PRIVATE KEY", store.getKey(alias, PASSWORD.toCharArray()).encoded)
        }

        private fun write(path: Path, label: String, bytes: ByteArray) {
            val body = Base64.getMimeEncoder(LINE, "\n".toByteArray()).encodeToString(bytes)
            Files.writeString(path, "-----BEGIN $label-----\n$body\n-----END $label-----\n")
        }
    }
}
