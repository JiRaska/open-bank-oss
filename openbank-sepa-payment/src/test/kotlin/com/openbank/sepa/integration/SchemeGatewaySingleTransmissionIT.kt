// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.integration

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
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
import io.mockk.every
import io.mockk.mockk
import io.quarkus.oidc.client.OidcClient
import io.quarkus.oidc.client.Tokens
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.faulttolerance.api.CircuitBreakerMaintenance
import io.smallrye.mutiny.Uni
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
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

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
        val requested = tokens(Uni.createFrom().failure(IllegalStateException("no token")))
        assertThat(failure().requestLeftThisProcess).isFalse()
        assertThat(received(TRANSFER_PATH)).isZero()
        assertThat(requested.get()).isEqualTo(ATTEMPTS)
    }

    /** The token arrives after the call timed out. The abandoned attempt must not send with it. */
    @Test
    fun `a token slower than the timeout sends nothing, not even when it arrives`() {
        val lateToken = mockk<Tokens> { every { accessToken } returns "late-token" }
        val requested = tokens(
            Uni.createFrom().item(lateToken).onItem().delayIt().by(Duration.ofMillis(SLOWER_THAN_TIMEOUT_MS.toLong())),
        )
        assertThat(failure().requestLeftThisProcess).isFalse()
        Thread.sleep(LATE_TOKEN_WAIT_MS)
        assertThat(requested.get()).isEqualTo(1)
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

    /** Replaces the token source for one test and counts how often the gateway asked it. */
    private fun tokens(answer: Uni<Tokens>): AtomicInteger {
        val requested = AtomicInteger()
        val client = mockk<OidcClient> {
            every { getTokens() } answers {
                requested.incrementAndGet()
                answer
            }
        }
        QuarkusMock.installMockForType(client, OidcClient::class.java)
        return requested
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
        const val SLOWER_THAN_TIMEOUT_MS = 6_500
        const val LATE_TOKEN_WAIT_MS = 3_000L
        const val ATTEMPTS = 3
        const val BREAKER_VOLUME = 4
    }
}
