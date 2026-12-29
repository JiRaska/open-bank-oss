// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.libs.testing.mtls.ListenerMaterial
import com.openbank.libs.testing.mtls.ProductionListenerProfile
import com.openbank.psd2.infrastructure.security.QwacTppIdentitySource
import com.openbank.psd2.infrastructure.security.TppIdentitySource
import io.quarkus.arc.ClientProxy
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import javax.net.ssl.SSLContext

/**
 * Who a TPP is comes from the certificate the listener verified, and from nothing a caller writes in a
 * request. Runs the listener keys of the `%prod` profile and the production [QwacTppIdentitySource].
 */
@QuarkusTest
@TestProfile(TppCertificateIdentityIT.Profile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_psd2_it")],
)
class TppCertificateIdentityIT {

    class Profile : ProductionListenerProfile() {
        override fun extraOverrides(): Map<String, String> = mapOf(
            "authz.enforce" to "false",
            "quarkus.arc.exclude-types" to "com.openbank.psd2.integration.HeaderTppIdentitySource",
        )

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(TppListenerMaterial::class.java),
            QuarkusTestProfile.TestResourceEntry(AisRealUpstreamIT.Upstreams::class.java),
        )
    }

    @Inject
    lateinit var identity: TppIdentitySource

    @BeforeEach
    fun noReadsYet() {
        AisRealUpstreamIT.STATE.clear()
        TppListenerMaterial.PRESENTED.clear()
    }

    @Test
    fun `the production identity source is the one in use`() {
        assertThat(ClientProxy.unwrap(identity)).isInstanceOf(QwacTppIdentitySource::class.java)
    }

    @Test
    fun `a spoofed header without a verified certificate reads nothing`() {
        val clients = mapOf(
            "http" to HttpClient.newHttpClient(),
            // TLS, but no client certificate.
            "https" to client(ListenerMaterial.sslContext(withClientCertificate = false)),
        )
        clients.forEach { (scheme, client) ->
            PATHS.forEach { path ->
                val response = get(client, scheme, path, spoof = true)
                assertThat(response.statusCode()).describedAs("$scheme $path").isEqualTo(401)
                assertThat(response.body()).contains("CERTIFICATE_MISSING")
            }
        }
        assertThat(AisRealUpstreamIT.STATE).doesNotContainKey("data.read")
    }

    @Test
    fun `the verified certificate names the TPP`() {
        val response = get(client(TppListenerMaterial.sslContext(TppListenerMaterial.AUTHORIZED)), "https", BALANCES)

        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200)
        assertThat(AisRealUpstreamIT.STATE).containsKey("data.read")
    }

    @Test
    fun `a header never overrides the certificate`() {
        val other = client(TppListenerMaterial.sslContext(TppListenerMaterial.OTHER))

        val response = get(other, "https", BALANCES, spoof = true)

        assertThat(response.statusCode()).isEqualTo(401)
        assertThat(response.body()).contains("CERTIFICATE_INVALID")
        assertThat(AisRealUpstreamIT.STATE).doesNotContainKey("data.read")
    }

    @Test
    fun `a trusted workload certificate that is not a PSD2 certificate names no TPP`() {
        val workload = client(ListenerMaterial.sslContext(withClientCertificate = true))

        val response = get(workload, "https", BALANCES, spoof = true)

        assertThat(response.statusCode()).isEqualTo(401)
        assertThat(response.body()).contains("CERTIFICATE_MISSING")
    }

    @Test
    fun `a certificate from an unknown issuer does not complete the handshake`() {
        val untrusted = client(TppListenerMaterial.sslContext(TppListenerMaterial.UNTRUSTED))

        assertThatThrownBy { get(untrusted, "https", BALANCES, spoof = true) }.isInstanceOf(IOException::class.java)
        assertThat(AisRealUpstreamIT.STATE).doesNotContainKey("data.read")
        // Refused although it was shown, not because the client kept it back.
        assertThat(TppListenerMaterial.PRESENTED).isNotEmpty()
            .allSatisfy { assertThat(it).contains("CN=${TppListenerMaterial.UNTRUSTED}") }

        // The same client code with a trusted certificate gets through, so the listener was up.
        val trusted = client(TppListenerMaterial.sslContext(TppListenerMaterial.AUTHORIZED))
        assertThat(get(trusted, "https", BALANCES).statusCode()).isEqualTo(200)
    }

    private fun client(context: SSLContext): HttpClient =
        HttpClient.newBuilder().sslContext(context).connectTimeout(TIMEOUT).build()

    private fun get(client: HttpClient, scheme: String, path: String, spoof: Boolean = false): HttpResponse<String> {
        val key = if (scheme == "https") "quarkus.http.test-ssl-port" else "quarkus.http.test-port"
        val port = ConfigProvider.getConfig().getValue(key, Int::class.java)
        val request = HttpRequest.newBuilder(URI.create("$scheme://localhost:$port$path"))
            .timeout(TIMEOUT)
            .header("Consent-ID", AisRealUpstreamIT.OWN)
            .header("X-Request-ID", "${UUID.randomUUID()}")
            .header("PSU-IP-Address", "192.0.2.10")
        if (spoof) {
            val tpp = FakeTppRegistryRestClient.AUTHORIZED_TPP
            request.header("X-TPP-ID", tpp)
                .header("SSL-CLIENT-S-DN", "OID.2.5.4.97=$tpp")
                .header("SSL-CLIENT-VERIFY", "SUCCESS")
                .header("X-Forwarded-Client-Cert", "Subject=\"OID.2.5.4.97=$tpp\"")
        }
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
    }

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(20)
        const val BALANCES = "/v1/accounts/${AisRealUpstreamIT.ACCOUNT}/balances"
        val PATHS = listOf(
            "/v1/accounts",
            BALANCES,
            "/v1/accounts/${AisRealUpstreamIT.ACCOUNT}/transactions",
            "/v1/consents/${AisRealUpstreamIT.OWN}",
            "/open-banking/v2/accounts",
            "/open-banking/v2/accounts/${AisRealUpstreamIT.ACCOUNT}/transactions",
        )
    }
}
