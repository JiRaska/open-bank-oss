// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.client

import com.openbank.delegation.application.port.out.GrantorAuthorityVerdict
import com.openbank.delegation.application.port.out.OwnershipVerdict
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.it.PostgresTestResource
import com.sun.net.httpserver.HttpServer
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import jakarta.ws.rs.NotFoundException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A 404 from the owning service is a definite "no", and every other failure is "could not tell".
 *
 * The answer has to cross real HTTP. The REST client reports a 404 as a `ClientWebApplicationException`,
 * never as a `NotFoundException`, so a mocked client that throws the latter passes against code that
 * turns every unknown id into an outage (#19315).
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(StatusByIdServer::class, restrictToAnnotatedClass = true)
class DownstreamNotFoundIT {
    @Inject
    lateinit var authority: RestGrantorAuthorityClient

    @Inject
    lateinit var ownership: RestResourceOwnershipClient

    @Inject
    lateinit var sca: ResilientScaChallengeClient

    @ConfigProperty(name = "quarkus.rest-client.sca-service.url")
    lateinit var serverUrl: String

    @Test
    fun `an unknown grantor is denied and a failing party-service is unverifiable`() {
        assertThat(runBlocking { authority.authorityFor(UNKNOWN, UNKNOWN) }.verdict)
            .isEqualTo(GrantorAuthorityVerdict.DENIED)
        assertThat(runBlocking { authority.authorityFor(FAILING, FAILING) }.verdict)
            .isEqualTo(GrantorAuthorityVerdict.UNVERIFIABLE)
        assertThat(runBlocking { authority.authorityFor(FORBIDDEN, FORBIDDEN) }.verdict)
            .isEqualTo(GrantorAuthorityVerdict.UNVERIFIABLE)
    }

    @ParameterizedTest
    @EnumSource(DelegationResourceType::class, mode = EnumSource.Mode.EXCLUDE, names = ["PAYMENT", "STATEMENT"])
    fun `an unknown resource is not owned and a failing owner service is unverifiable`(type: DelegationResourceType) {
        assertThat(runBlocking { ownership.verifyOwnership(GRANTOR, type, UNKNOWN) })
            .isEqualTo(OwnershipVerdict.NOT_OWNED)
        assertThat(runBlocking { ownership.verifyOwnership(GRANTOR, type, FAILING) })
            .isEqualTo(OwnershipVerdict.UNVERIFIABLE)
        assertThat(runBlocking { ownership.verifyOwnership(GRANTOR, type, FORBIDDEN) })
            .isEqualTo(OwnershipVerdict.UNVERIFIABLE)
    }

    @Test
    fun `an unknown challenge is reported as not found and a failing sca-service is not`() {
        assertThat(catchThrowable { runBlocking { sca.getChallenge(UNKNOWN) } })
            .isInstanceOf(NotFoundException::class.java)
        assertThat(catchThrowable { runBlocking { sca.getChallenge(FAILING) } })
            .isNotNull()
            .isNotInstanceOf(NotFoundException::class.java)
    }

    /** The breaker opens at five failures in ten calls, and an open breaker refuses every customer's ceremony. */
    @Test
    fun `unknown challenges are asked for once each and leave the circuit breaker closed`() {
        val unknown = (1..LOOKUPS).map { UUID.fromString("00000404-0000-4000-8000-%012d".format(it + 100)) }

        unknown.forEach { id ->
            assertThat(catchThrowable { runBlocking { sca.getChallenge(id) } })
                .isInstanceOf(NotFoundException::class.java)
        }

        assertThat(unknown.map(::requestsFor)).containsOnly(1)
    }

    @Test
    fun `an unknown party is ineligible and a failing pid-service is an error`() {
        // Built by hand: another test in this module replaces the injected pid-service client with a script.
        val pid = QuarkusRestClientBuilder.newBuilder().baseUri(URI(serverUrl)).build(PidServiceRestClient::class.java)
        val eligibility = ResilientPartyEligibilityClient(pid)

        val unknown = runBlocking { eligibility.eligibilityOf(UNKNOWN) }
        assertThat(unknown.partyId).isEqualTo(UNKNOWN)
        assertThat(unknown.active).isFalse()
        assertThat(unknown.kycLevel).isEqualTo("NONE")

        assertThat(catchThrowable { runBlocking { eligibility.eligibilityOf(FAILING) } }).isNotNull()
        assertThat(catchThrowable { runBlocking { eligibility.eligibilityOf(FORBIDDEN) } }).isNotNull()
    }

    private fun requestsFor(id: UUID): Int = URI("$serverUrl/requests/$id").toURL().readText().toInt()

    private companion object {
        const val LOOKUPS = 12
        val GRANTOR: UUID = UUID.fromString("00000200-0000-4000-8000-000000000001")
        val UNKNOWN: UUID = UUID.fromString("00000404-0000-4000-8000-000000000001")
        val FAILING: UUID = UUID.fromString("00000500-0000-4000-8000-000000000001")
        val FORBIDDEN: UUID = UUID.fromString("00000403-0000-4000-8000-000000000001")
    }
}

/** Answers every request with the status written in the first block of the id in its path. */
class StatusByIdServer : QuarkusTestResourceLifecycleManager {
    private var server: HttpServer? = null

    override fun start(): Map<String, String> {
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val requests = ConcurrentHashMap<String, Int>()
        http.createContext("/requests/") { exchange ->
            val body = (requests[exchange.requestURI.path.substringAfterLast('/')] ?: 0).toString().toByteArray()
            exchange.sendResponseHeaders(OK, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        http.createContext("/") { exchange ->
            requests.merge(exchange.requestURI.path.substringAfterLast('/'), 1, Int::plus)
            val status = ID.find(exchange.requestURI.path)?.groupValues?.get(1)?.toInt() ?: NO_ID
            val body = """{"status":$status}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        http.start()
        server = http
        return SERVICES.associate { "quarkus.rest-client.$it.url" to "http://127.0.0.1:${http.address.port}" }
    }

    override fun stop() {
        server?.stop(0)
    }

    private companion object {
        val ID = Regex("/00000(\\d{3})-")
        const val NO_ID = 500
        const val OK = 200
        val SERVICES = listOf(
            "party-service",
            "account-service",
            "card-issuance-service",
            "document-service",
            "sca-service",
        )
    }
}
