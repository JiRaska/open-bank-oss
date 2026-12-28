// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.kyb.infrastructure.rest

import com.openbank.kyb.application.usecase.FactoringIdentity
import com.openbank.kyb.application.usecase.FactoringIdentityService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class FactoringIdentityResourceTest {
    private val service = mockk<FactoringIdentityService>()
    private val party = UUID.randomUUID()
    private val client = "openbank-factoring"

    @Test
    fun `rejects a human, a different client and contradictory machine claims before reading anything`(): Unit =
        runBlocking {
            for (resource in listOf(
                endpoint(client, "synthetic-operator"),
                endpoint("openbank-edge", "service-account-openbank-edge"),
                endpoint("openbank-edge", "service-account-openbank-factoring"),
                endpoint(client, "service-account-openbank-other"),
            )) {
                val result = resource.read(party)
                assertThat(result.status).isEqualTo(Response.Status.FORBIDDEN.statusCode)
                assertThat(result.hasEntity()).isFalse()
                assertThat(result.getHeaderString(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store")
            }
            coVerify(exactly = 0) { service.current(any()) }
        }

    @Test
    fun `the named caller can read a revision but cannot mistake an outage for absent evidence`(): Unit = runBlocking {
        val resource = endpoint(client, "service-account-openbank-factoring")
        val evidence =
            FactoringIdentity(party, UUID.randomUUID(), "00000001", Instant.parse("2026-01-01T00:00:00Z"), 1L)
        coEvery { service.current(party) } returns evidence
        val verified = resource.read(party)
        assertThat(verified.status).isEqualTo(Response.Status.OK.statusCode)
        assertThat(verified.entity).isEqualTo(evidence)
        assertThat(verified.getHeaderString(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store")

        coEvery { service.current(party) } returns null
        val missing = resource.read(party)
        assertThat(missing.status).isEqualTo(Response.Status.NOT_FOUND.statusCode)
        assertThat(missing.hasEntity()).isFalse()
        assertThat(missing.getHeaderString(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store")

        coEvery { service.current(party) } throws IllegalStateException("synthetic upstream failure")
        val unavailable = resource.read(party)
        assertThat(unavailable.status).isEqualTo(Response.Status.SERVICE_UNAVAILABLE.statusCode)
        assertThat(unavailable.hasEntity()).isFalse()
        assertThat(unavailable.getHeaderString(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store")
    }

    private fun endpoint(clientId: String, username: String): FactoringIdentityResource {
        val jwt = object : JsonWebToken {
            private val claims =
                mapOf("sub" to "synthetic-subject", "preferred_username" to username, "azp" to clientId)
            override fun getName(): String = username
            override fun getClaimNames(): Set<String> = claims.keys

            @Suppress("UNCHECKED_CAST")
            override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
        }
        val identity = QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
        return FactoringIdentityResource(service, identity)
    }
}
