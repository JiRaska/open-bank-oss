// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.contract

import com.openbank.delegation.contract.McpClientGrantProviderFixture.Companion.CLIENT
import com.openbank.delegation.contract.McpClientGrantProviderFixture.Companion.JKT
import com.openbank.delegation.contract.McpClientGrantProviderFixture.Companion.PARTY
import com.openbank.delegation.integration.SpendReservationOutboxWriteIT
import com.openbank.delegation.it.PostgresTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.RestAssured.given
import io.restassured.config.SSLConfig
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * Phase one of the ADR-0383 D3 rollout: in `report` mode the guard evaluates exactly what
 * `enforce` would, counts it under `decision=would_refuse` by reason, and ADMITS — so a delegation
 * pod that rolls before mcp-service never refuses a live customer call. Same listener and key
 * material as [McpTransportGuardIT]; only the mode differs. The pinned certificate counts nothing.
 */
@QuarkusTest
@TestProfile(McpTransportReportModeIT.ReportTransport::class)
@QuarkusTestResource(SpendReservationOutboxWriteIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class McpTransportReportModeIT {

    class ReportTransport : QuarkusTestProfile {
        override fun getEnabledAlternatives(): Set<Class<*>> =
            setOf(McpClientGrantProviderFixture.FakeResolver::class.java)

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> =
            listOf(QuarkusTestProfile.TestResourceEntry(McpTransportGuardIT.Material::class.java))

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.delegation.mcp-transport.mode" to "report",
            "openbank.delegation.mcp-transport.caller-identity" to McpTransportGuardIT.PINNED_SAN,
            "quarkus.http.ssl.client-auth" to "request",
            "quarkus.http.insecure-requests" to "enabled",
            "quarkus.http.ssl.protocols" to "TLSv1.3",
            "quarkus.http.test-ssl-port" to "0",
            "quarkus.http.auth.permission.api-bearer-only.paths" to "/api/*",
            "quarkus.http.auth.permission.api-bearer-only.policy" to "permit",
            "quarkus.http.auth.permission.api-bearer-only.auth-mechanism" to "bearer",
        ).flatMap { (k, v) -> listOf(k to v, "%test.$k" to v) }.toMap()
    }

    @Inject
    lateinit var meters: MeterRegistry

    @ConfigProperty(name = "quarkus.http.test-ssl-port")
    lateinit var sslPort: String

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var plainPort: String

    private fun count(reason: String, decision: String): Double =
        meters.get("openbank.delegation.mcp.transport.refused")
            .tags("reason", reason, "decision", decision).counter().count()

    private fun tls(cert: String?): RequestSpecification {
        val dir = Path.of(System.getProperty(McpTransportGuardIT.DIR))
        var ssl = SSLConfig.sslConfig().relaxedHTTPSValidation("TLSv1.3")
        if (cert != null) ssl = ssl.keyStore(dir.resolve("$cert.p12").toFile(), McpTransportGuardIT.PASSWORD)
        return given().baseUri("https://localhost").port(sslPort.toInt())
            .config(RestAssured.config().sslConfig(ssl))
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
    fun `report mode admits every caller but counts what enforce would refuse, by reason`() {
        val before = REASONS.associateWith { count(it, "would_refuse") }
        val refusedBefore = REASONS.sumOf { count(it, "refused") }

        resolve(given().port(plainPort.toInt())).statusCode(200)
        resolve(tls(null)).statusCode(200)
        resolve(tls("other")).statusCode(200)
        resolve(tls("pinned")).statusCode(200)

        REASONS.forEach { reason ->
            assertThat(count(reason, "would_refuse"))
                .describedAs("one would_refuse for $reason; the pinned certificate counts nothing")
                .isEqualTo(before.getValue(reason) + 1)
        }
        assertThat(REASONS.sumOf { count(it, "refused") })
            .describedAs("report mode never refuses")
            .isEqualTo(refusedBefore)
    }

    private companion object {
        val REASONS = listOf("plaintext", "no_certificate", "identity_mismatch")
    }
}
