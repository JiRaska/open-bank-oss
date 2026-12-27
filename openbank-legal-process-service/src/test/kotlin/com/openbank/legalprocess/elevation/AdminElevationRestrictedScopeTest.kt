// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.MigratedPostgres
import com.openbank.legalprocess.reply.LEGAL_RESTRICTED
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.UUID

/**
 * ADR-0406 D7 (owner decision 2026-12-18): the restricted (tipping-off) scope. Each test is the
 * negative case of one guard: explicit flag, second-person approval in every environment, the
 * 30-minute ceiling, machine exclusion, and an audit row that carries the case id and nothing else.
 */
class AdminElevationRestrictedScopeTest {
    private fun request(restricted: Boolean, access: String = "READ") = ElevationRequest.validate(
        "Review a restricted seizure for issue triage",
        "OB-77",
        listOf("ROLE_LEGAL_SUPERVISOR"),
        access,
        restricted,
    )

    private fun store() = PostgresAdminElevationStore(db.dataSource) { null }

    private fun newSettings(requireApproval: Boolean, ttl: Duration, restrictedTtl: Duration) = AdminElevationSettings(
        enabled = true,
        requireApproval = requireApproval,
        ttl = ttl,
        restrictedTtl = restrictedTtl,
        isdsEnvironment = "PUBLIC_TEST",
        isdsProduction = false,
        deploymentEnvironment = Optional.of(AdminElevationSettings.SANDBOX),
        authzEnforced = true,
    )

    private fun settings(requireApproval: Boolean, ttl: Duration = Duration.ofMinutes(60)) =
        newSettings(requireApproval, ttl, Duration.ofMinutes(30))

    // --- the explicit flag ---------------------------------------------------------------------

    @Test
    fun `restricted is never implied by WRITE or by a legal role`() {
        assertFalse(request(restricted = false, access = "WRITE").restricted)
        val counsel = ElevationRequest.validate(
            "Review a restricted seizure for issue triage",
            "OB-77",
            listOf("ROLE_LEGAL_COUNSEL"),
            "WRITE",
        )
        assertFalse(counsel.restricted)
        assertTrue(request(restricted = true).restricted)
    }

    // --- second-person approval in every environment -------------------------------------------

    @Test
    fun `restricted always needs approval, even where ordinary approval is off (sandbox shape)`() {
        val sandbox = settings(requireApproval = false)
        assertFalse(sandbox.approvalRequired(false), "control: ordinary scope is self-granted in the sandbox")
        assertTrue(sandbox.approvalRequired(true))
    }

    @Test
    fun `the store refuses to self-grant a restricted elevation`() {
        assertThrows(IllegalStateException::class.java) {
            store().request(
                "maker-${UUID.randomUUID()}",
                request(true),
                requireApproval = false,
                ttl = Duration.ofMinutes(30),
            )
        }
    }

    @Test
    fun `a restricted request is pending, grants nothing, and the maker cannot approve it`() {
        val store = store()
        val maker = "maker-${UUID.randomUUID()}"
        val pending = store.request(maker, request(true), requireApproval = true, ttl = Duration.ofMinutes(30))
        assertEquals(ElevationStatus.PENDING_APPROVAL, pending.status)
        assertTrue(pending.restricted)
        assertNull(store.live(maker))
        assertThrows(ElevationConflictException::class.java) { store.approve(pending.id, maker, settings(false), true) }
        store.end(maker)
    }

    @Test
    fun `a restricted request is approvable even where ordinary approval is off, and an ordinary one is not`() {
        val store = store()
        val maker = "maker-${UUID.randomUUID()}"
        val pending = store.request(maker, request(true), requireApproval = true, ttl = Duration.ofMinutes(30))
        val active = store.approve(pending.id, "checker", settings(requireApproval = false), true)
        assertEquals("checker", active.approvedBy)
        assertTrue(active.restrictedGranted())
        store.end(maker)

        val ordinaryMaker = "maker-${UUID.randomUUID()}"
        val ordinary = store.request(
            ordinaryMaker,
            request(false),
            requireApproval = true,
            ttl = Duration.ofMinutes(60),
        )
        assertThrows(NoSuchElementException::class.java) {
            store.approve(ordinary.id, "checker", settings(requireApproval = false), false)
        }
        store.end(ordinaryMaker)
    }

    @Test
    fun `the database refuses an active restricted row without a different approver`() {
        val subject = "db-${UUID.randomUUID()}"
        val error = assertThrows(SQLException::class.java) {
            db.dataSource.connection.use { c ->
                c.prepareStatement(
                    """
                    INSERT INTO legal_admin_elevation
                      (elevation_id, subject, roles, access, reason, ticket_ref, status, granted_at, expires_at, restricted)
                    VALUES (gen_random_uuid(), ?, ARRAY['ROLE_LEGAL_SUPERVISOR'], 'READ', 'Review a restricted seizure now',
                            'OB-1', 'ACTIVE', now(), now() + interval '10 minutes', TRUE)
                    """.trimIndent(),
                ).use {
                    it.setString(1, subject)
                    it.executeUpdate()
                }
            }
        }
        assertTrue(error.message.orEmpty().contains("legal_admin_elevation_restricted_approved"), error.message)
    }

    // --- the 30-minute ceiling ------------------------------------------------------------------

    @Test
    fun `a restricted grant lasts 30 minutes even when the ordinary TTL is 60`() {
        val store = store()
        val maker = "maker-${UUID.randomUUID()}"
        val pending = store.request(maker, request(true), requireApproval = true, ttl = Duration.ofMinutes(30))
        val active = store.approve(
            pending.id,
            "checker",
            settings(requireApproval = true, ttl = Duration.ofMinutes(60)),
            acknowledgedRestricted = true,
        )
        assertEquals(Duration.ofMinutes(30), Duration.between(active.grantedAt, active.expiresAt))
        val original = store.clock
        try {
            store.clock = java.time.Clock.offset(original, Duration.ofMinutes(31))
            assertNull(store.live(maker), "denied after 30 minutes")
        } finally {
            store.clock = original
            store.end(maker)
        }
    }

    @Test
    fun `the database refuses a restricted row that outlives 30 minutes`() {
        val error = assertThrows(SQLException::class.java) {
            db.dataSource.connection.use { c ->
                c.createStatement().use {
                    it.executeUpdate(
                        """
                        INSERT INTO legal_admin_elevation
                          (elevation_id, subject, roles, access, reason, ticket_ref, status, approved_by, granted_at, expires_at, restricted)
                        VALUES (gen_random_uuid(), 'long-${UUID.randomUUID()}', ARRAY['ROLE_LEGAL_SUPERVISOR'], 'READ',
                                'Review a restricted seizure now', 'OB-1', 'ACTIVE', 'checker', now(), now() + interval '31 minutes', TRUE)
                        """.trimIndent(),
                    )
                }
            }
        }
        assertTrue(error.message.orEmpty().contains("legal_admin_elevation_restricted_ttl"), error.message)
    }

    @Test
    fun `settings refuse a restricted TTL above 30 minutes`() {
        assertThrows(IllegalStateException::class.java) {
            newSettings(true, Duration.ofMinutes(60), Duration.ofMinutes(31))
        }
    }

    @Test
    fun `the restricted TTL is never longer than the ordinary one`() {
        assertEquals(
            Duration.ofMinutes(20),
            settings(true, ttl = Duration.ofMinutes(20)).ttlFor(true),
            "never longer than the ordinary TTL",
        )
    }

    // --- the role the augmentor adds ------------------------------------------------------------

    private fun elevation(restricted: Boolean, approvedBy: String?) = AdminElevation(
        UUID.randomUUID(), "admin-sub", listOf("ROLE_LEGAL_SUPERVISOR"), ElevationAccess.READ,
        "Review a restricted seizure now", "OB-1", ElevationStatus.ACTIVE, Instant.now(), approvedBy,
        Instant.now(), Instant.now().plus(Duration.ofMinutes(30)), restricted,
    )

    private val admin = QuarkusSecurityIdentity.builder()
        .setPrincipal(Jwt("admin-sub"))
        .addRole(ROLE_ADMIN)
        .build()

    private fun restrictedRole(e: AdminElevation) = AdminElevationAugmentor.elevate(admin, e).hasRole(LEGAL_RESTRICTED)

    @Test
    fun `an approved restricted record adds legal restricted`() {
        assertTrue(restrictedRole(elevation(true, "checker")))
    }

    @Test
    fun `an unapproved restricted record adds no legal restricted`() {
        assertFalse(restrictedRole(elevation(true, null)))
    }

    @Test
    fun `a self-approved restricted record adds no legal restricted`() {
        assertFalse(restrictedRole(elevation(true, "admin-sub")))
    }

    @Test
    fun `an approved record without the flag adds no legal restricted`() {
        assertFalse(restrictedRole(elevation(false, "checker")))
    }

    @Test
    fun `policy is told when a restricted record lacks approval`() {
        val attrs = AdminElevationAugmentor.elevate(admin, elevation(true, null))
            .getAttribute<Map<String, Any?>>(ELEVATION_ATTRIBUTE)
        assertEquals(true, attrs["restricted"])
        assertEquals(false, attrs["approved"])
    }

    @Test
    fun `a machine can never elevate, restricted or not`() {
        val machine = QuarkusSecurityIdentity.builder()
            .setPrincipal(Jwt("m2m-sub", azp = "openbank-services", username = "service-account-openbank-services"))
            .addRole(ROLE_ADMIN)
            .build()
        assertFalse(AdminElevationAugmentor.eligible(true, machine))
    }

    // --- the audit row: case id, never content ---------------------------------------------------

    @Test
    fun `restricted requests are audited with the case id only, and the chain still verifies`() {
        val store = PostgresAdminElevationStore(db.dataSource) { anchor() }
        val maker = "maker-${UUID.randomUUID()}"
        val pending = store.request(maker, request(true), requireApproval = true, ttl = Duration.ofMinutes(30))
        store.approve(pending.id, "checker", settings(true), true)
        val live = store.live(maker)!!
        val caseId = UUID.randomUUID()
        assertTrue(store.recordUse(live, maker, "GET", "/api/v1/legal-cases/$caseId", caseId))
        assertEquals(caseId, caseOf(pending.id))
        store.end(maker)

        val ordinaryMaker = "maker-${UUID.randomUUID()}"
        store.request(ordinaryMaker, request(false), requireApproval = false, ttl = Duration.ofMinutes(60))
        val ordinary = store.live(ordinaryMaker)!!
        assertTrue(store.recordUse(ordinary, ordinaryMaker, "GET", "/api/v1/legal-cases/$caseId", caseId))
        assertNull(caseOf(ordinary.id), "an ordinary elevation never records a case id")
        store.end(ordinaryMaker)

        assertNull(store.verifyChain())
    }

    @Test
    fun `the database refuses a case id on an ordinary log row`() {
        MigratedPostgres().use { isolated ->
            val store = PostgresAdminElevationStore(isolated.dataSource) { null }
            store.request("maker", request(false), requireApproval = false, ttl = Duration.ofMinutes(60))
            val error = assertThrows(SQLException::class.java) {
                isolated.dataSource.connection.use { c ->
                    c.createStatement().use {
                        it.executeUpdate(
                            """
                            INSERT INTO legal_admin_elevation_log
                              (seq, elevation_id, event, actor_subject, http_method, path, roles, access, reason,
                               ticket_ref, expires_at, recorded_at, prev_hash, record_hash, case_id)
                            SELECT seq + 1000, elevation_id, 'REQUEST', actor_subject, 'GET', '/x', roles, access, reason,
                                   ticket_ref, expires_at, recorded_at, prev_hash, record_hash, gen_random_uuid()
                            FROM legal_admin_elevation_log ORDER BY seq LIMIT 1
                            """.trimIndent(),
                        )
                    }
                }
            }
            assertTrue(
                error.message.orEmpty().contains("legal_admin_elevation_log_case_only_restricted"),
                error.message,
            )
        }
    }

    @Test
    fun `rewriting the audited case id breaks the chain`() {
        MigratedPostgres().use { isolated ->
            val store = PostgresAdminElevationStore(isolated.dataSource) { anchor(isolated) }
            val pending = store.request("maker", request(true), requireApproval = true, ttl = Duration.ofMinutes(30))
            store.approve(pending.id, "checker", settings(true), true)
            val live = store.live("maker")!!
            assertTrue(store.recordUse(live, "maker", "GET", "/api/v1/legal-cases/x", UUID.randomUUID()))
            assertNull(store.verifyChain(), "control: the untouched chain verifies")
            isolated.dataSource.connection.use { c ->
                c.createStatement().use {
                    it.execute("ALTER TABLE legal_admin_elevation_log DISABLE TRIGGER USER")
                    it.execute(
                        "UPDATE legal_admin_elevation_log SET case_id = gen_random_uuid() WHERE event = 'REQUEST'",
                    )
                }
            }
            assertNotNull(store.verifyChain())
        }
    }

    private fun caseOf(id: UUID): UUID? = db.dataSource.connection.use { c ->
        c.prepareStatement(
            "SELECT case_id FROM legal_admin_elevation_log WHERE elevation_id = ? AND event = 'REQUEST'",
        ).use {
            it.setObject(1, id)
            it.executeQuery().use { rs -> rs.takeIf(ResultSet::next)?.getObject(1, UUID::class.java) }
        }
    }

    private fun anchor(from: MigratedPostgres = db): AdminElevationAnchor? = from.dataSource.connection.use { c ->
        c.createStatement().use { st ->
            st.executeQuery(ANCHOR_SQL).use { it.toAnchor() }
        }
    }

    private fun ResultSet.toAnchor(): AdminElevationAnchor? =
        if (next()) AdminElevationAnchor(getLong(1), getString(2)) else null

    private class Jwt(
        private val sub: String,
        private val azp: String = "openbank-admin-ui",
        private val username: String = "elevation-admin",
    ) : JsonWebToken {
        override fun getName(): String = username

        override fun getClaimNames(): Set<String> = setOf("sub", "azp", "preferred_username")

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> getClaim(claimName: String): T? = when (claimName) {
            "sub" -> sub
            "azp" -> azp
            "preferred_username" -> username
            else -> null
        } as? T
    }

    companion object {
        private val db = MigratedPostgres()
        private const val ANCHOR_SQL =
            "SELECT seq, hash FROM legal_admin_elevation_anchor_outbox ORDER BY seq DESC LIMIT 1"

        @JvmStatic
        @AfterAll
        fun stop() = db.close()
    }
}
