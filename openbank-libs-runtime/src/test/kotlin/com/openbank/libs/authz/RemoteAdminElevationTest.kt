// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.libs.authz

import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class RemoteAdminElevationTest {
    private val now = Instant.parse("2026-12-18T10:00:00Z")

    private fun identity(azp: String = "openbank-admin-ui", username: String = "admin", sub: String? = "admin-sub") =
        QuarkusSecurityIdentity.builder()
            .setPrincipal(
                mockk<JsonWebToken> {
                    every { name } returns username
                    every { subject } returns sub
                    every { getClaim<Any?>("azp") } returns azp
                    every { getClaim<Any?>("preferred_username") } returns username
                },
            )
            .addRole("ROLE_ADMIN")
            .build()

    private fun record(
        subject: String = "admin-sub",
        roles: List<String> = listOf("ROLE_LEGAL_APPROVER"),
        access: String = "WRITE",
        expiresAt: Instant = now.plusSeconds(600),
        id: String = "e-1",
    ) = VerifiedAdminElevation(id, subject, roles, access, expiresAt)

    @Test
    fun `a verified live record adds its legal roles and the OPA attribute`() {
        val elevated = RemoteAdminElevation.elevate(identity(), record(), now)
        assertTrue(elevated.hasRole("ROLE_LEGAL_APPROVER"))
        assertTrue(elevated.hasRole("ROLE_ADMIN"))
        val attrs = adminElevationAttributes(elevated)
        assertEquals("e-1", attrs["admin_elevation_id"])
        assertEquals(now.plusSeconds(600).epochSecond, attrs["admin_elevation_expires_at"])
        assertEquals(listOf("ROLE_LEGAL_APPROVER"), attrs["admin_elevation_roles"])
        assertEquals("WRITE", attrs["admin_elevation_access"])
        assertEquals(record(), RemoteAdminElevation.verified(elevated))
    }

    @Test
    fun `every mismatch leaves the identity untouched`() {
        val base = identity()
        listOf(
            null,
            record(subject = "someone-else"),
            record(expiresAt = now),
            record(expiresAt = now.minusSeconds(1)),
            record(access = "ALL"),
            record(roles = emptyList()),
            record(roles = listOf("ROLE_LEGAL_APPROVER", "legal:restricted")),
            record(roles = listOf("ROLE_ADMIN")),
            record(id = " "),
        ).forEach { candidate ->
            val out = RemoteAdminElevation.elevate(base, candidate, now)
            assertSame(base, out, "$candidate")
            assertNull(RemoteAdminElevation.verified(out))
            assertEquals(emptyMap<String, Any?>(), adminElevationAttributes(out))
        }
    }

    @Test
    fun `only a verified human ADMIN with a sub and the flag on is eligible`() {
        assertTrue(RemoteAdminElevation.eligible(true, identity()))
        assertFalse(RemoteAdminElevation.eligible(false, identity()), "flag off")
        assertFalse(
            RemoteAdminElevation.eligible(true, identity("openbank-services", "service-account-openbank-services")),
            "machine",
        )
        assertFalse(RemoteAdminElevation.eligible(true, identity(sub = null)), "no sub")
        val operator = QuarkusSecurityIdentity.builder(identity()).build().let {
            QuarkusSecurityIdentity.builder().setPrincipal(it.principal).addRole("ROLE_OPERATOR").build()
        }
        assertFalse(RemoteAdminElevation.eligible(true, operator), "not an ADMIN")
    }
}
