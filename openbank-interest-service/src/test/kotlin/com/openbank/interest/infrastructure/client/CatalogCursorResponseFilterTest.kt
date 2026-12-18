// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.client

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.HttpMethod
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientResponseContext
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.junit.jupiter.api.Test
import java.net.URI

internal class CatalogCursorResponseFilterTest {
    private val registry = SimpleMeterRegistry()
    private val filter = CatalogCursorResponseFilter(CatalogCursorResponseMetrics(registry))

    @Test
    fun `records only received denied cursor responses under fixed status labels`() {
        respond(401)
        respond(403)
        respond(403, "/api/v2/events?after=fixture-cursor")
        respond(401, "/catalog-proxy/api/v2/events")
        respond(401, "/api/v2/events-archive")
        respond(200)
        respond(500)
        respond(401, "/api/v2/revisions/fixture")
        respond(403, "/api/v2/events", HttpMethod.POST)

        assertThat(registry.meters.map { it.id.getTag("status") }).containsExactlyInAnyOrder("401", "403")
        val metric = "openbank.interest.catalog.cursor.auth.responses"
        assertThat(registry.get(metric).tag("status", "401").counter().count()).isEqualTo(2.0)
        assertThat(registry.get(metric).tag("status", "403").counter().count()).isEqualTo(2.0)
        assertThat(registry.meters).allSatisfy {
            assertThat(it.id.tags.map { tag -> tag.key }).containsExactly("status")
        }
    }

    @Test
    fun `registers the filter on the Catalog client only`() {
        assertThat(providers(ProductCatalogClient::class.java)).contains(CatalogCursorResponseFilter::class.java)
        listOf(LedgerRestClient::class.java, TransactionServiceClient::class.java, AccountServiceClient::class.java)
            .forEach { client ->
                assertThat(providers(client)).doesNotContain(CatalogCursorResponseFilter::class.java)
            }
    }

    private fun respond(status: Int, path: String = "/api/v2/events", method: String = HttpMethod.GET) {
        val request = mockk<ClientRequestContext>()
        every { request.uri } returns URI.create("https://catalog.example.test$path")
        every { request.method } returns method
        val response = mockk<ClientResponseContext>()
        every { response.status } returns status
        filter.filter(request, response)
    }

    private fun providers(client: Class<*>): List<Class<*>> =
        client.getAnnotationsByType(RegisterProvider::class.java).map { it.value.java }
}
