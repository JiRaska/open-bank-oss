// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.integration

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.http.Fault
import com.openbank.libs.domain.money.Money
import com.openbank.sepa.application.port.out.SchemeGatewayPort
import com.openbank.sepa.application.port.out.SchemeGatewayUnavailableException
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.infrastructure.client.ClearingSimulatorClient
import com.openbank.sepa.infrastructure.client.SchemeGatewayAdapter
import io.quarkus.oidc.client.OidcClient
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.faulttolerance.api.CircuitBreakerMaintenance
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.net.URI
import java.time.Instant
import java.util.UUID

/**
 * #19423: what the scheme receives when the call fails, counted at the server behind the real REST client
 * and the real fault-tolerance interceptors. A unit test calls the adapter without them and cannot see a
 * retry that sends the pacs.008 again.
 */
@QuarkusTest
@QuarkusTestResource(com.openbank.sepa.it.PostgresRedisTestResource::class)
@QuarkusTestResource(ClearingSimulatorWireMockResource::class)
class SchemeGatewaySingleTransmissionIT {

    @Inject
    lateinit var schemeGateway: SchemeGatewayPort

    @Inject
    lateinit var breakers: CircuitBreakerMaintenance

    @Inject
    lateinit var oidcClients: Instance<OidcClient>

    private val server get() = ClearingSimulatorWireMockResource.server

    @BeforeEach
    fun clean() {
        breakers.resetAll()
        server.resetRequests()
    }

    @AfterEach
    fun restore() {
        breakers.resetAll()
        server.stubFor(
            post(urlEqualTo(TOKEN_PATH)).willReturn(
                okJson("""{"access_token":"test-token","token_type":"Bearer","expires_in":300}"""),
            ),
        )
        ClearingSimulatorWireMockResource.stubSettle()
    }

    @Test
    fun `a timeout is sent once and reported as possibly sent`() {
        scheme(aResponse().withStatus(200).withFixedDelay(SLOWER_THAN_TIMEOUT_MS))
        assertThat(failure().requestLeftThisProcess).isTrue()
        assertThat(received(TRANSFER_PATH)).isEqualTo(1)
    }

    @Test
    fun `a reset connection is sent once and reported as possibly sent`() {
        scheme(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        assertThat(failure().requestLeftThisProcess).isTrue()
        assertThat(received(TRANSFER_PATH)).isEqualTo(1)
    }

    @Test
    fun `a server error is sent once and reported as possibly sent`() {
        scheme(aResponse().withStatus(503))
        assertThat(failure().requestLeftThisProcess).isTrue()
        assertThat(received(TRANSFER_PATH)).isEqualTo(1)
    }

    @Test
    fun `a missing service token is retried and reported as not sent`() {
        server.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(aResponse().withStatus(500)))
        assertThat(failure().requestLeftThisProcess).isFalse()
        assertThat(received(TRANSFER_PATH)).isZero()
        assertThat(received(TOKEN_PATH)).isGreaterThanOrEqualTo(ATTEMPTS)
    }

    /** The token arrives after the call timed out. The abandoned attempt must not send with it. */
    @Test
    fun `a token slower than the timeout sends nothing, not even when it arrives`() {
        server.stubFor(
            post(urlEqualTo(TOKEN_PATH)).willReturn(
                okJson("""{"access_token":"late-token","token_type":"Bearer","expires_in":300}""")
                    .withFixedDelay(SLOWER_THAN_TIMEOUT_MS),
            ),
        )
        assertThat(failure().requestLeftThisProcess).isFalse()
        Thread.sleep(LATE_TOKEN_WAIT_MS)
        assertThat(received(TOKEN_PATH)).isEqualTo(1)
        assertThat(received(TRANSFER_PATH)).isZero()
    }

    @Test
    fun `an open circuit breaker is reported as not sent`() {
        scheme(aResponse().withStatus(503))
        repeat(BREAKER_VOLUME) { failure() }
        server.resetRequests()
        assertThat(failure().requestLeftThisProcess).isFalse()
        assertThat(received(TRANSFER_PATH)).isZero()
    }

    @Test
    fun `a refused connection is reported as not sent`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val client = QuarkusRestClientBuilder.newBuilder()
            .baseUri(URI("http://localhost:$closedPort")).build(ClearingSimulatorClient::class.java)
        val unreachable = SchemeGatewayAdapter(client, ownBankBic = "OPBKCZ22", oidcClient = oidcClients)
            .also { it.self = it }
        assertThat(failure(unreachable).requestLeftThisProcess).isFalse()
    }

    private fun scheme(response: ResponseDefinitionBuilder) {
        server.stubFor(post(urlEqualTo(TRANSFER_PATH)).willReturn(response))
    }

    private fun received(path: String) = server.findAll(postRequestedFor(urlEqualTo(path))).size

    private fun failure(gateway: SchemeGatewayPort = schemeGateway): SchemeGatewayUnavailableException =
        catchThrowableOfType(SchemeGatewayUnavailableException::class.java) {
            runBlocking { gateway.submit(payment()) }
        }

    private fun payment(): SepaPayment {
        val now = Instant.now()
        val id = UUID.randomUUID()
        return SepaPayment(
            id = id, idempotencyKey = "once-$id", type = SepaPaymentType.SCT,
            status = SepaPaymentStatus.VALIDATED, debtorAccountId = UUID.randomUUID(),
            debtorIban = "DE89370400440532013000", debtorName = "Synthetic payer",
            creditorIban = "FR1420041010050500013M02606", creditorName = "Synthetic payee",
            creditorBic = "BNPAFRPPXXX", amount = Money.of("42.50", "EUR"),
            remittanceInfo = null, endToEndId = "ONCE-0001", rejectReason = null, rejectDetail = null,
            submittedAt = now, completedAt = null, createdAt = now, updatedAt = now,
        )
    }

    private companion object {
        const val TRANSFER_PATH = ClearingSimulatorWireMockResource.CREDIT_TRANSFERS_PATH
        const val TOKEN_PATH = "/token"
        const val SLOWER_THAN_TIMEOUT_MS = 6_500
        const val LATE_TOKEN_WAIT_MS = 3_000L
        const val ATTEMPTS = 3
        const val BREAKER_VOLUME = 4
    }
}
