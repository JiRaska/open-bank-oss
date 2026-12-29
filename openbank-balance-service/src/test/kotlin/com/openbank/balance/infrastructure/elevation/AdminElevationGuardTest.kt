// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.balance.infrastructure.elevation

import com.openbank.libs.authz.ADMIN_ELEVATION_IDENTITY_ATTRIBUTE
import com.openbank.libs.authz.RemoteAdminElevation
import com.openbank.libs.authz.VerifiedAdminElevation
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.security.identity.AuthenticationRequestContext
import io.quarkus.security.identity.CurrentIdentityAssociation
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.container.ContainerRequestContext
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

/**
 * ADR-0406 slice 2 guards in this service: each negative case the ADR names is denied (the
 * identity stays a plain ADMIN, which holds no legal role) and every elevated request is admitted
 * by legal-process or refused (403) or, when legal-process cannot answer, refused (503).
 */
class AdminElevationGuardTest {
    private val now = Instant.parse("2026-12-18T10:00:00Z")
    private val verifier = mockk<AdminElevationVerifier>()
    private val context = mockk<AuthenticationRequestContext>(relaxed = true)

    private fun augmentor(enabled: Boolean = true) =
        AdminElevationAugmentor(AdminElevationSettings(enabled, Optional.of("sandbox"), true), verifier).also {
            it.clock =
                Clock.fixed(now, ZoneOffset.UTC)
        }

    private fun identity(azp: String = "openbank-admin-ui", username: String = "admin", sub: String = "admin-sub") =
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
        expiresAt: Instant = now.plusSeconds(600),
        access: String = "WRITE",
    ) = VerifiedAdminElevation("e-1", subject, listOf("ROLE_LEGAL_APPROVER"), access, expiresAt)

    private fun augment(id: SecurityIdentity, enabled: Boolean = true): SecurityIdentity =
        augmentor(enabled).augment(id, context).await().indefinitely()

    private fun assertNotElevated(out: SecurityIdentity) {
        assertFalse(out.hasRole("ROLE_LEGAL_APPROVER"))
        assertNull(out.getAttribute<Any?>(ADMIN_ELEVATION_IDENTITY_ATTRIBUTE))
        assertNull(RemoteAdminElevation.verified(out))
    }

    @Test
    fun `a live record verified at legal-process grants its legal role`() {
        every { verifier.live("admin-sub") } returns Uni.createFrom().item(record())
        val out = augment(identity())
        assertTrue(out.hasRole("ROLE_LEGAL_APPROVER"))
        assertEquals(record(), RemoteAdminElevation.verified(out))
    }

    @Test
    fun `flag off - legal-process is never asked and nothing is granted`() {
        val id = identity()
        assertSame(id, augment(id, enabled = false))
        verify(exactly = 0) { verifier.live(any()) }
    }

    @Test
    fun `expired record is denied`() {
        every { verifier.live("admin-sub") } returns Uni.createFrom().item(record(expiresAt = now.minusSeconds(1)))
        assertNotElevated(augment(identity()))
    }

    @Test
    fun `a record for another admin (spoofed or swapped) is denied`() {
        every { verifier.live("admin-sub") } returns Uni.createFrom().item(record(subject = "someone-else"))
        assertNotElevated(augment(identity()))
    }

    @Test
    fun `no record is denied`() {
        every { verifier.live("admin-sub") } returns Uni.createFrom().nullItem()
        assertNotElevated(augment(identity()))
    }

    @Test
    fun `a machine is never elevated and legal-process is never asked`() {
        val machine = identity(azp = "openbank-services", username = "service-account-openbank-services")
        assertSame(machine, augment(machine))
        verify(exactly = 0) { verifier.live(any()) }
    }

    @Test
    fun `legal-process down - fail closed, not elevated`() {
        every { verifier.live("admin-sub") } returns Uni.createFrom().failure(ProcessingException("connection refused"))
        assertNotElevated(augment(identity()))
    }

    private fun filter(identity: SecurityIdentity): Int? {
        val association = mockk<CurrentIdentityAssociation> {
            every { deferredIdentity } returns Uni.createFrom().item(identity)
        }
        val request = mockk<ContainerRequestContext> {
            every { method } returns "POST"
            every { uriInfo.path } returns "/api/v1/balances/legal/disbursements/t1/void-approvals"
        }
        return AdminElevationAuditFilter(association, verifier).admit(request).await().indefinitely()?.status
    }

    @Test
    fun `an elevated request is admitted only after legal-process chains it`() {
        every { verifier.live("admin-sub") } returns Uni.createFrom().item(record())
        every { verifier.admit(record(), "POST", any()) } returns Uni.createFrom().item(true)
        assertNull(filter(augment(identity())))
        verify(exactly = 1) {
            verifier.admit(record(), "POST", "/api/v1/balances/legal/disbursements/t1/void-approvals")
        }
    }

    @Test
    fun `legal-process refuses the use (ended, expired, spoofed id) - 403`() {
        every { verifier.live("admin-sub") } returns Uni.createFrom().item(record())
        every { verifier.admit(any(), any(), any()) } returns Uni.createFrom().item(false)
        assertEquals(403, filter(augment(identity())))
    }

    @Test
    fun `legal-process down at admission - 503, never an unaudited elevated request`() {
        every { verifier.live("admin-sub") } returns Uni.createFrom().item(record())
        every { verifier.admit(any(), any(), any()) } returns Uni.createFrom().failure(ProcessingException("timeout"))
        assertEquals(503, filter(augment(identity())))
    }

    @Test
    fun `a request not made under an elevation is not touched`() {
        assertNull(filter(identity()))
        verify(exactly = 0) { verifier.admit(any(), any(), any()) }
    }
}
