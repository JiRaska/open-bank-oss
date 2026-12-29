// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.account.infrastructure.elevation

import com.openbank.libs.authz.VerifiedAdminElevation
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.WebApplicationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

/** Only a 404 means "no elevation" and only 403/404/409 mean "refused"; anything else is "could not ask". */
class LegalProcessElevationVerifierTest {
    private val client = mockk<LegalProcessElevationClient>()
    private val verifier = LegalProcessElevationVerifier(client)
    private val expires = Instant.parse("2026-12-18T11:00:00Z")
    private val dto = LiveElevationDto("e-1", "admin-sub", listOf("ROLE_LEGAL_APPROVER"), "WRITE", expires)
    private val record = VerifiedAdminElevation("e-1", "admin-sub", listOf("ROLE_LEGAL_APPROVER"), "WRITE", expires)

    private fun http(status: Int) = WebApplicationException(status)

    @Test
    fun `live maps the record, 404 to none, and keeps every other failure a failure`() {
        every { client.live("admin-sub") } returns Uni.createFrom().item(dto)
        assertEquals(record, verifier.live("admin-sub").await().indefinitely())

        every { client.live("admin-sub") } returns Uni.createFrom().failure(http(404))
        assertNull(verifier.live("admin-sub").await().indefinitely())

        every { client.live("admin-sub") } returns Uni.createFrom().item(dto.copy(expiresAt = null))
        assertNull(verifier.live("admin-sub").await().indefinitely(), "an incomplete answer is no elevation")

        listOf(http(500), http(401), ProcessingException("down")).forEach { failure ->
            every { client.live("admin-sub") } returns Uni.createFrom().failure(failure)
            assertThrows<Exception> { verifier.live("admin-sub").await().indefinitely() }
        }
    }

    @Test
    fun `admit is true only for the same record, false on refusal, failure when legal-process cannot answer`() {
        every { client.use("e-1", any()) } returns Uni.createFrom().item(dto)
        assertTrue(verifier.admit(record, "POST", "/x").await().indefinitely())

        every { client.use("e-1", any()) } returns Uni.createFrom().item(dto.copy(subject = "someone-else"))
        assertFalse(verifier.admit(record, "POST", "/x").await().indefinitely())

        listOf(403, 404, 409).forEach { status ->
            every { client.use("e-1", any()) } returns Uni.createFrom().failure(http(status))
            assertFalse(verifier.admit(record, "POST", "/x").await().indefinitely(), "$status")
        }
        listOf(http(500), http(503), ProcessingException("down")).forEach { failure ->
            every { client.use("e-1", any()) } returns Uni.createFrom().failure(failure)
            assertThrows<Exception> { verifier.admit(record, "POST", "/x").await().indefinitely() }
        }
    }
}
