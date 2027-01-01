// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.integration

import com.openbank.libs.fincrime.admission.UnavailableCause
import com.openbank.sepa.application.port.out.AccountOwnerLookup
import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.infrastructure.client.AccountServiceClient
import com.openbank.sepa.it.PostgresRedisTestResource
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import io.quarkus.oidc.client.OidcClient
import io.quarkus.oidc.client.Tokens
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.smallrye.mutiny.Uni
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.UUID

/** The answers of account-service over real HTTP: only the body tells a missing account from a missing route. */
@QuarkusTest
@QuarkusTestResource(SepaPaymentBootSmokeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresRedisTestResource::class)
class AccountStandingLookupIT {

    private fun answering(status: Int, body: String, test: suspend (AccountServiceClient) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            val token = mockk<Tokens> { every { accessToken } returns "synthetic" }
            val oidc = mockk<OidcClient> { every { tokens } returns Uni.createFrom().item(token) }
            val instance = mockk<Instance<OidcClient>> { every { get() } returns oidc }
            runBlocking { test(AccountServiceClient(instance, "http://localhost:${server.address.port}")) }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an account that account-service does not hold is refused and has no owner`() {
        answering(404, """{"code":"ACCOUNT_NOT_FOUND"}""") { client ->
            assertThat(client.debtorStanding(UUID.randomUUID()))
                .isEqualTo(AccountStandingLookup.Known(mayDebit = false))
            assertThat(client.ownerOf(UUID.randomUUID())).isEqualTo(AccountOwnerLookup.NoSuchAccount)
        }
    }

    @Test
    fun `a 404 that does not come from the account lookup is no answer`() {
        for (body in listOf("""{"code":"NOT_FOUND"}""", "not json")) {
            answering(404, body) { client ->
                assertThat(client.debtorStanding(UUID.randomUUID()))
                    .isEqualTo(AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN))
                assertThat(client.ownerOf(UUID.randomUUID())).isEqualTo(AccountOwnerLookup.Unavailable)
            }
        }
    }
}
