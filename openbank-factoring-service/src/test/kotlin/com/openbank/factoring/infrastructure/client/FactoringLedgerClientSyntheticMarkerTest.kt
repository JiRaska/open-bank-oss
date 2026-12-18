// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.core.MultivaluedHashMap
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Ledger-service refuses a factoring journal that is not marked synthetic. */
class FactoringLedgerClientSyntheticMarkerTest {
    @Test
    fun `the ledger client registers the filter that marks every journal synthetic`() {
        val providers = FactoringLedgerClient::class.java
            .getAnnotationsByType(RegisterProvider::class.java)
            .map { it.value }

        assertTrue(FactoringSyntheticRequestFilter::class in providers, "registered providers: $providers")
    }

    @Test
    fun `the filter sets the marker without depending on the incoming request`() {
        val headers = MultivaluedHashMap<String, Any>()
        val context = mockk<ClientRequestContext> { every { this@mockk.headers } returns headers }

        FactoringSyntheticRequestFilter().filter(context)

        assertEquals(listOf<Any>("true"), headers["x-openbank-synthetic"])
    }
}
