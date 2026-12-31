// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.contract

import au.com.dius.pact.provider.junitsupport.loader.PactBroker
import au.com.dius.pact.provider.junitsupport.loader.PactBrokerLoader
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Proves that the Pact JVM version on the test classpath limits a broker replay to one consumer.
 *
 * `.github/scripts/service-ci-steps/verify-provider.sh` scopes a transaction replay with the system
 * properties in [SCOPE] and accepts only a Pact JVM version for which this was shown. The loader
 * under test is built from the real `@PactBroker` annotation of
 * [TransactionPactProviderVerificationTest], against a local broker that holds pacts of two
 * consumers. The unscoped cases are the controls: they must load both, otherwise the scoped cases
 * would pass without any filter.
 */
class TransactionPactConsumerSelectorTest {

    private val mapper = jacksonObjectMapper()
    private val selectionRequests = CopyOnWriteArrayList<JsonNode>()
    private val previous = mutableMapOf<String, String?>()
    private lateinit var broker: HttpServer
    private lateinit var baseUrl: String
    private var modernEndpoint = true
    private var selectionStatus = HTTP_OK

    @BeforeEach
    fun startBroker() {
        broker = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        baseUrl = "http://${broker.address.address.hostAddress}:${broker.address.port}"
        broker.createContext("/") { exchange -> exchange.use { respond(it) } }
        broker.start()
        (SCOPE.keys + BASE_PROPERTIES).forEach { previous[it] = System.getProperty(it) }
        SCOPE.keys.forEach { System.clearProperty(it) }
        System.setProperty("pactbroker.url", baseUrl)
        System.setProperty("pactbroker.enablePending", "false")
        System.setProperty("pactbroker.providerBranch", "main")
    }

    @AfterEach
    fun stopBroker() {
        broker.stop(0)
        previous.forEach { (key, value) ->
            if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        }
    }

    @Test
    fun `scoped replay asks the broker for exactly the requested consumer`() {
        SCOPE.forEach { (key, value) -> System.setProperty(key, value) }

        assertThat(loadedConsumers()).containsExactly(REQUESTED)

        val request = selectionRequests.single()
        assertThat(request["consumerVersionSelectors"])
            .isEqualTo(mapper.readTree("""[{"consumer":"$REQUESTED","mainBranch":true}]"""))
        // Pending or work-in-progress pacts would add consumers that the selector did not name.
        assertThat(request["includePendingStatus"].asBoolean()).isFalse()
        assertThat(request.has("includeWipPactsSince")).isFalse()
    }

    @Test
    fun `without the selector the same broker returns every consumer`() {
        assertThat(loadedConsumers()).containsExactlyInAnyOrder(REQUESTED, OTHER)
    }

    /** Why the script also sets the raw selector: without it the main branch is not requested. */
    @Test
    fun `the consumers property alone selects the consumer but not its main branch`() {
        System.setProperty("pactbroker.consumers", REQUESTED)

        assertThat(loadedConsumers()).containsExactly(REQUESTED)

        val selector = selectionRequests.single()["consumerVersionSelectors"].single()
        assertThat(selector["consumer"].asText()).isEqualTo(REQUESTED)
        assertThat(selector.has("mainBranch")).isFalse()
    }

    @Test
    fun `scoped replay keeps only the requested consumer on a broker without selectors`() {
        modernEndpoint = false
        SCOPE.forEach { (key, value) -> System.setProperty(key, value) }

        assertThat(loadedConsumers()).containsExactly(REQUESTED)
        assertThat(selectionRequests).isEmpty()
    }

    @Test
    fun `unscoped replay on a broker without selectors returns every consumer`() {
        modernEndpoint = false

        assertThat(loadedConsumers()).containsExactlyInAnyOrder(REQUESTED, OTHER)
    }

    /**
     * The loader must report the rejection, not return an empty list. The provider test ignores I/O errors
     * from the broker, so refusing a replay with nothing to verify is the job of [TransactionPactConsumerScope].
     */
    @Test
    fun `a broker that rejects the login is reported instead of read as no pacts`() {
        selectionStatus = HTTP_UNAUTHORIZED
        SCOPE.forEach { (key, value) -> System.setProperty(key, value) }

        assertThatThrownBy { loadedConsumers() }.hasFieldOrPropertyWithValue("status", HTTP_UNAUTHORIZED)
        assertThat(selectionRequests).hasSize(1)
    }

    private fun loadedConsumers(): List<String> {
        val annotation = TransactionPactProviderVerificationTest::class.java.getAnnotation(PactBroker::class.java)
        return PactBrokerLoader(annotation).load(PROVIDER).map { it.consumer.name }
    }

    private fun respond(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val body: Any = when {
            path == "/" -> mapOf("_links" to mapOf(indexLink()))

            path == "/selection" -> {
                val request = mapper.readTree(exchange.requestBody)
                selectionRequests.add(request)
                mapOf("_embedded" to mapOf("pacts" to selected(request).map(::selectedPact)))
            }

            path == "/latest" -> mapOf("_links" to mapOf("pb:pacts" to listOf(REQUESTED, OTHER).map(::pactLink)))

            path.startsWith("/pact/") -> pact(path.removePrefix("/pact/"))

            else -> error("unexpected broker request $path")
        }
        val bytes = mapper.writeValueAsBytes(body)
        exchange.responseHeaders.add("Content-Type", "application/hal+json")
        exchange.sendResponseHeaders(if (path == "/selection") selectionStatus else HTTP_OK, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    private fun indexLink(): Pair<String, Any> = if (modernEndpoint) {
        "pb:provider-pacts-for-verification" to mapOf("href" to "$baseUrl/selection")
    } else {
        "pb:latest-provider-pacts" to mapOf("href" to "$baseUrl/latest")
    }

    /** Like the real broker: a selector that names a consumer returns that consumer only. */
    private fun selected(request: JsonNode): List<String> {
        val named = request["consumerVersionSelectors"].mapNotNull { it["consumer"]?.asText() }
        return listOf(REQUESTED, OTHER).filter { named.isEmpty() || it in named }
    }

    private fun pactLink(consumer: String) = mapOf("href" to "$baseUrl/pact/$consumer", "name" to consumer)

    private fun selectedPact(consumer: String) = mapOf(
        "verificationProperties" to mapOf("notices" to emptyList<Any>()),
        "_links" to mapOf("self" to pactLink(consumer)),
    )

    private fun pact(consumer: String) = mapOf(
        "consumer" to mapOf("name" to consumer),
        "provider" to mapOf("name" to PROVIDER),
        "interactions" to listOf(
            mapOf(
                "description" to "a request from $consumer",
                "request" to mapOf("method" to "GET", "path" to "/api/v1/transactions"),
                "response" to mapOf("status" to HTTP_OK),
            ),
        ),
        "metadata" to mapOf("pactSpecification" to mapOf("version" to "3.0.0")),
    )

    private inline fun HttpExchange.use(block: (HttpExchange) -> Unit) = try {
        block(this)
    } finally {
        close()
    }

    private companion object {
        const val PROVIDER = "openbank-transaction-service"
        const val REQUESTED = "openbank-billing-service"
        const val OTHER = "openbank-sepa-payment"
        const val HTTP_OK = 200
        const val HTTP_UNAUTHORIZED = 401

        /** The properties verify-provider.sh sets on the Gradle Test task for a scoped replay. */
        val SCOPE = mapOf(
            "pactbroker.consumers" to REQUESTED,
            "pactbroker.consumerversionselectors.rawjson" to """[{"consumer":"$REQUESTED","mainBranch":true}]""",
            "pactbroker.includeWipPactsSince" to "",
        )
        val BASE_PROPERTIES = listOf("pactbroker.url", "pactbroker.enablePending", "pactbroker.providerBranch")
    }
}
