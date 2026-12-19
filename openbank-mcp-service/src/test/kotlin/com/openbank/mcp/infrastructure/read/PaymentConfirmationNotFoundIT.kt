// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.read

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.mcp.application.port.out.ConsentContext
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import jakarta.ws.rs.WebApplicationException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.net.InetSocketAddress
import java.util.UUID

/**
 * The payment lookup over the real REST clients and a real HTTP 404 (#19337). A faked client cannot
 * prove this: it throws whatever the test author believes the REST client throws. The requested id
 * itself tells the fake downstream what each rail answers, so the tests share no state.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
@QuarkusTestResource(PaymentConfirmationNotFoundIT.FakePaymentRails::class)
class PaymentConfirmationNotFoundIT {

    @Inject
    @RestClient
    lateinit var sepa: SepaPaymentServiceClient

    @Inject
    @RestClient
    lateinit var domestic: DomesticPaymentServiceClient

    private val ctx =
        ConsentContext(agentId = "agent:it", consentId = UUID.randomUUID().toString(), grantedAccounts = emptyList())

    private fun lookUp(sepaStatus: Int, domesticStatus: Int) = RealPaymentConfirmationReadPort(
        FakeConsentValidateClient(valid = true, grantedAccounts = listOf(IBAN)),
        accountServiceStub(byId = mapOf(DEBTOR to ObjectMapper().createObjectNode().put("accountNumber", IBAN))),
        sepa,
        domestic,
    ).getPaymentConfirmation(ctx, UUID(sepaStatus.toLong(), domesticStatus.toLong()).toString())

    @Test
    fun `a payment SEPA does not know is found on the domestic rail`() {
        assertThat(lookUp(NOT_FOUND, OK).path("rail").asText()).isEqualTo("DOMESTIC")
    }

    @Test
    fun `a payment neither rail knows is reported as not found`() {
        assertThatThrownBy { lookUp(NOT_FOUND, NOT_FOUND) }.isInstanceOf(NoSuchElementException::class.java)
    }

    /** SEPA failing must not fall through: the domestic rail would answer 200 here. */
    @ParameterizedTest
    @CsvSource("500,200,500", "403,200,403", "404,500,500", "404,403,403")
    fun `any other status stays an error`(sepaStatus: Int, domesticStatus: Int, expected: Int) {
        assertThatThrownBy { lookUp(sepaStatus, domesticStatus) }
            .isInstanceOfSatisfying(WebApplicationException::class.java) {
                assertThat(it.response.status).isEqualTo(expected)
            }
    }

    /** Answers each rail with the status carried in the requested id: high half SEPA, low half domestic. */
    class FakePaymentRails : QuarkusTestResourceLifecycleManager {
        private lateinit var server: HttpServer

        override fun start(): Map<String, String> {
            server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/api/v1/sepa-payments/") { ex ->
                answer(ex, idOf(ex).mostSignificantBits.toInt())
            }
            server.createContext("/api/v1/domestic-payments/") { ex ->
                answer(ex, idOf(ex).leastSignificantBits.toInt())
            }
            server.start()
            val url = "http://127.0.0.1:${server.address.port}"
            return mapOf(
                "quarkus.rest-client.sepa-payment-service.url" to url,
                "quarkus.rest-client.domestic-payment-service.url" to url,
            )
        }

        private fun idOf(ex: HttpExchange): UUID = UUID.fromString(ex.requestURI.path.substringAfterLast('/'))

        private fun answer(ex: HttpExchange, status: Int) {
            val body = """{"debtorIban":"$IBAN","debtorAccountId":"$DEBTOR"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        override fun stop() = server.stop(0)
    }

    private companion object {
        const val OK = 200
        const val NOT_FOUND = 404
        const val IBAN = "CZ01"
        val DEBTOR: UUID = UUID(1, 2)
    }
}
