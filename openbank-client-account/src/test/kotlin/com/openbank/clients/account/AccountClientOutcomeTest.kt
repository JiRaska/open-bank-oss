// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.clients.account

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.clients.account.api.AccountsApi
import com.openbank.clients.account.model.AccountBalanceResponse
import com.openbank.clients.account.model.AccountPage
import com.openbank.clients.account.model.AccountResponse
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.client.ClientBuilder
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.MultivaluedMap
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.MessageBodyReader
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.lang.reflect.Type
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID

/**
 * The classification rule of [AccountClient], over REAL sockets with a REAL JAX-RS client: a 404, an
 * unreadable 2xx and a refused connection are exactly the cases a mocked Response cannot show.
 */
class AccountClientOutcomeTest {

    private val mapper: ObjectMapper = jacksonObjectMapper().registerModule(JavaTimeModule())
    private val client = ClientBuilder.newBuilder().register(JsonReader(mapper)).build()
    private lateinit var server: HttpServer
    private var status = 200
    private var body: String? = null

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = body?.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, if (bytes == null) -1 else bytes.size.toLong())
            bytes?.let { exchange.responseBody.write(it) }
            exchange.close()
        }
        server.start()
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        client.close()
    }

    private fun get(port: Int = server.address.port): Uni<Response> = Uni.createFrom().item {
        client.target("http://127.0.0.1:$port/api/v1/accounts/x").request().get()
    }

    private fun lookup() = AccountClient.classify(get()).await().indefinitely()

    @Test
    fun `200 with a readable body is Found with the account`() {
        val id = UUID.randomUUID()
        val party = UUID.randomUUID()
        body = """{"id":"$id","partyId":"$party","status":"ACTIVE"}"""

        val found = lookup() as AccountLookup.Found

        assertThat(found.account.id).isEqualTo(id)
        assertThat(found.account.partyId).isEqualTo(party)
    }

    @Test
    fun `a status value the generated enum does not know still yields Found`() {
        val party = UUID.randomUUID()
        body = """{"id":"${UUID.randomUUID()}","partyId":"$party","status":"SOME_FUTURE_STATUS","newField":true}"""

        val found = lookup() as AccountLookup.Found

        assertThat(found.account.partyId).isEqualTo(party)
        assertThat(found.account.status).isNull()
    }

    @Test
    fun `the tolerance is scoped to this client - a default mapper still rejects the unknown status`() {
        val strict = jacksonObjectMapper().registerModule(JavaTimeModule())
        assertThatThrownBy {
            strict.readValue("""{"status":"SOME_FUTURE_STATUS"}""", AccountResponse::class.java)
        }.isInstanceOf(com.fasterxml.jackson.databind.exc.InvalidFormatException::class.java)
    }

    @Test
    fun `404 is NotFound, not a failure`() {
        status = 404
        body = """{"code":"NOT_FOUND"}"""

        assertThat(lookup()).isEqualTo(AccountLookup.NotFound)
    }

    @Test
    fun `200 whose body cannot be read is AccountBodyException`() {
        body = """{"id":"not-a-uuid"}"""

        assertThatThrownBy { lookup() }.isInstanceOf(AccountBodyException::class.java)
    }

    @Test
    fun `204 with no body is AccountBodyException`() {
        status = 204

        assertThatThrownBy { lookup() }.isInstanceOf(AccountBodyException::class.java)
    }

    @Test
    fun `403 and 503 are AccountHttpException carrying the status`() {
        for (s in listOf(403, 503)) {
            status = s
            body = "{}"
            assertThatThrownBy { lookup() }
                .isInstanceOfSatisfying(AccountHttpException::class.java) { assertThat(it.status).isEqualTo(s) }
        }
    }

    @Test
    fun `a refused connection is thrown unchanged`() {
        val closedPort = ServerSocket(0).use { it.localPort }

        assertThatThrownBy { AccountClient.classify(get(closedPort)).await().indefinitely() }
            .isInstanceOf(ProcessingException::class.java)
    }

    @Test
    fun `a thrown WebApplicationException is classified like a returned Response`() {
        fun thrown(s: Int): Uni<Response> {
            val response = mockk<Response>(relaxed = true)
            every { response.status } returns s
            return Uni.createFrom().failure(WebApplicationException(response))
        }

        assertThat(AccountClient.classify(thrown(404)).await().indefinitely()).isEqualTo(AccountLookup.NotFound)
        assertThatThrownBy { AccountClient.classify(thrown(500)).await().indefinitely() }
            .isInstanceOfSatisfying(AccountHttpException::class.java) {
                assertThat(it.status).isEqualTo(500)
                assertThat(it.cause).isInstanceOf(WebApplicationException::class.java)
            }
    }

    @Test
    fun `every Response is closed, also on the throwing path`() {
        val response = mockk<Response>(relaxed = true)
        every { response.status } returns 500

        assertThatThrownBy { AccountClient.classify(Uni.createFrom().item(response)).await().indefinitely() }
            .isInstanceOf(AccountHttpException::class.java)
        verify { response.close() }
    }

    // --- the listing and balance reads (interest-service's accrual run, ADR-0319 #13169): the
    // same classification as the single-account reads, minus the 404-as-answer neither read has.

    @Test
    fun `the public listing facade forwards limit and cursor to the generated API`() {
        val api = mockk<AccountsApi>()
        every { api.listActiveAccounts(100, "cursor-1") } returns Uni.createFrom().item(
            rawJson("""{"data":[],"pagination":{"limit":100,"hasNextPage":false}}"""),
        )

        val page = AccountClient(api).listActiveAccounts(100, "cursor-1").await().indefinitely()

        assertThat(page.data).isEmpty()
        verify(exactly = 1) { api.listActiveAccounts(100, "cursor-1") }
    }

    @Test
    fun `the public balance facade forwards a null currency to the generated API`() {
        val api = mockk<AccountsApi>()
        val accountId = UUID.randomUUID()
        every { api.getAccountBalance(accountId, null) } returns Uni.createFrom().item(
            rawJson("""{"accountId":"$accountId","currentBalance":1000.5,"currencyCode":"CZK"}"""),
        )

        val balance = AccountClient(api).getAccountBalance(accountId).await().indefinitely()

        assertThat(balance.accountId).isEqualTo(accountId)
        verify(exactly = 1) { api.getAccountBalance(accountId, null) }
    }

    @Test
    fun `ACTIVE listing binds both pages using the provider cursor and stops at the last page`() {
        val api = mockk<AccountsApi>()
        every { api.listActiveAccounts(1, null) } returns Uni.createFrom().item(
            rawJson(
                """
                {
                  "data":[{"id":"${UUID.randomUUID()}","productId":"p-1","accountType":"CURRENT","currencyCode":"CZK"}],
                  "pagination":{"limit":1,"hasNextPage":true,"nextCursor":"c-2"}
                }
                """.trimIndent(),
            ),
        )
        every { api.listActiveAccounts(1, "c-2") } returns Uni.createFrom().item(
            rawJson(
                """
                {
                  "data":[{"id":"${UUID.randomUUID()}","productId":"p-1","accountType":"CURRENT","currencyCode":"CZK"}],
                  "pagination":{"limit":1,"hasNextPage":false}
                }
                """.trimIndent(),
            ),
        )

        val client = AccountClient(api)
        val first = client.listActiveAccounts(1, null).await().indefinitely()
        assertThat(first.data).hasSize(1)
        val firstPagination = requireNotNull(first.pagination)
        assertThat(firstPagination.limit).isEqualTo(1)
        assertThat(firstPagination.hasNextPage).isTrue()
        assertThat(firstPagination.nextCursor).isEqualTo("c-2")

        val second = client.listActiveAccounts(1, firstPagination.nextCursor).await().indefinitely()
        assertThat(second.data).hasSize(1)
        assertThat(second.pagination?.limit).isEqualTo(1)
        assertThat(second.pagination?.hasNextPage).isFalse()
        assertThat(second.pagination?.nextCursor).isNull()
        verify(exactly = 1) { api.listActiveAccounts(1, null) }
        verify(exactly = 1) { api.listActiveAccounts(1, "c-2") }
    }

    @Test
    fun `a listing 404 is AccountHttpException, not an empty page`() {
        status = 404

        assertThatThrownBy {
            AccountClient.classifyBody(get(), AccountPage::class.java).await().indefinitely()
        }.isInstanceOfSatisfying(AccountHttpException::class.java) { assertThat(it.status).isEqualTo(404) }
    }

    // --- the party-scoped list (document-service's framework-agreement clause, ADR-0319 #13169):
    // the same classification as the other list-style reads.

    @Test
    fun `a readable party-scoped page is the listing answer`() {
        body =
            """{"data":[{"id":"${UUID.randomUUID()}","accountNumber":"CZ6508000000192000145399",""" +
            """"accountType":"CURRENT","productId":"${UUID.randomUUID()}","status":"ACTIVE"}]}"""

        val page = AccountClient.classifyBody(get(), AccountPage::class.java).await().indefinitely()

        assertThat(page.data).hasSize(1)
        assertThat(page.data!!.first().accountNumber).isEqualTo("CZ6508000000192000145399")
    }

    @Test
    fun `an unreadable party-scoped page is AccountBodyException`() {
        body = """{"data":"not-an-array"}"""

        assertThatThrownBy {
            AccountClient.classifyBody(get(), AccountPage::class.java).await().indefinitely()
        }.isInstanceOf(AccountBodyException::class.java)
    }

    @Test
    fun `a readable balance body is the balance answer`() {
        val accountId = UUID.randomUUID()
        body = """{"accountId":"$accountId","currentBalance":1000.5,"currencyCode":"CZK"}"""

        val balance = AccountClient.classifyBody(get(), AccountBalanceResponse::class.java).await().indefinitely()

        assertThat(balance.accountId).isEqualTo(accountId)
        assertThat(balance.currentBalance).isEqualByComparingTo("1000.5")
    }

    @Test
    fun `an unreadable balance body is AccountBodyException`() {
        body = """{"accountId":"not-a-uuid"}"""

        assertThatThrownBy {
            AccountClient.classifyBody(get(), AccountBalanceResponse::class.java).await().indefinitely()
        }.isInstanceOf(AccountBodyException::class.java)
    }

    @Test
    fun `balance 403 is AccountHttpException carrying the status`() {
        status = 403
        body = "{}"

        assertThatThrownBy {
            AccountClient.classifyBody(get(), AccountBalanceResponse::class.java).await().indefinitely()
        }.isInstanceOfSatisfying(AccountHttpException::class.java) { assertThat(it.status).isEqualTo(403) }
    }

    private fun rawJson(body: String): Response = mockk(relaxed = true) {
        every { status } returns 200
        every { hasEntity() } returns true
        every { readEntity(InputStream::class.java) } returns ByteArrayInputStream(body.toByteArray())
    }

    private class JsonReader(private val mapper: ObjectMapper) : MessageBodyReader<Any> {
        override fun isReadable(
            type: Class<*>,
            genericType: Type?,
            annotations: Array<out Annotation>?,
            mediaType: MediaType?,
        ) = !InputStream::class.java.isAssignableFrom(type)

        override fun readFrom(
            type: Class<Any>,
            genericType: Type?,
            annotations: Array<out Annotation>?,
            mediaType: MediaType?,
            httpHeaders: MultivaluedMap<String, String>?,
            entityStream: InputStream,
        ): Any = mapper.readValue(entityStream, type)
    }
}
