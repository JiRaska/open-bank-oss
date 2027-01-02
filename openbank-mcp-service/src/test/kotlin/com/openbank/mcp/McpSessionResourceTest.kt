// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp

import com.openbank.mcp.infrastructure.mcp.CallerContextResolver
import com.openbank.mcp.infrastructure.persistence.AgentSessionEntity
import com.openbank.mcp.infrastructure.persistence.AgentSessionRepository
import com.openbank.mcp.infrastructure.rest.CreateSessionRequest
import com.openbank.mcp.infrastructure.rest.CurrentOperatorSession
import com.openbank.mcp.infrastructure.rest.McpSessionResource
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID

/**
 * Plain-unit coverage of the session issuance contract (ADR-0224 D2): the role ceiling is
 * intersected with the caller's own roles server-side, and an empty intersection is refused —
 * a session can never exceed its owner's authority.
 */
class McpSessionResourceTest {

    private val saved = mutableListOf<AgentSessionEntity>()

    private val repo = object : AgentSessionRepository() {
        override suspend fun save(session: AgentSessionEntity) {
            saved += session
        }
    }

    private val clock = Clock.fixed(Instant.parse("2026-07-31T10:00:00Z"), ZoneOffset.UTC)

    /**
     * [operator] is the display name (`preferred_username`); [sub] is what the session is keyed
     * on. They are separate parameters on purpose — keying on the display name is #3182.
     */
    private fun resource(
        operator: String,
        roles: Set<String>,
        sub: String = "11111111-1111-1111-1111-111111111111",
        repository: AgentSessionRepository = repo,
    ) = McpSessionResource(repository, clock, 15).apply {
        identity = QuarkusSecurityIdentity.builder()
            .setPrincipal { operator }
            .apply { roles.forEach { addRole(it) } }
            .build() as SecurityIdentity
        jwt = TestJsonWebToken(mapOf("sub" to sub, "preferred_username" to operator))
    }

    private val session = AgentSessionEntity().apply {
        id = UUID.randomUUID()
        subject = "staff-id"
        roleCeiling = """["ROLE_OPERATOR","ROLE_COMPLIANCE"]"""
        clientId = "admin-ui"
        jti = "bound-key"
        expiresAt = Instant.now(clock).plusSeconds(120)
    }

    private val staff = mapOf(
        "sub" to "staff-id",
        "preferred_username" to "operator",
        "azp" to "openbank-admin-ui",
        "aud" to CallerContextResolver.MCP_AUDIENCE,
        "jti" to "bound-key",
        "realm_access" to mapOf("roles" to listOf("ROLE_OPERATOR", "ROLE_COMPLIANCE", "ROLE_AUDITOR")),
    )

    private fun currentResource(
        claims: Map<String, Any?> = staff,
        enabled: Boolean = true,
        roles: Set<String> = setOf("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_AUDITOR"),
    ): McpSessionResource {
        val store = object : AgentSessionRepository() {
            override suspend fun findActiveByJti(jti: String, asOf: Instant): AgentSessionEntity? =
                session.takeIf { it.jti == jti && it.revokedAt == null && it.expiresAt > asOf }
        }
        return resource("operator", roles, repository = store).apply {
            jwt = TestJsonWebToken(claims)
            callerResolver = CallerContextResolver(jwt, enabled, store, clock, Optional.of("customer-issuer"))
        }
    }

    @Test
    fun `current returns only the exchanged operator's id client and live intersected roles`(): Unit = runBlocking {
        val response = currentResource().current()
        assertThat(response.status).isEqualTo(200)
        assertThat(response.getHeaderString("Cache-Control")).isEqualTo("no-store")
        assertThat(response.entity).isEqualTo(CurrentOperatorSession(session.id, "admin-ui", listOf("ROLE_OPERATOR")))
    }

    @Test
    fun `current admits neither a session identifier nor an unbound or foreign bearer`(): Unit = runBlocking {
        val variants = listOf(
            staff - "jti",
            staff - "preferred_username",
            staff + ("preferred_username" to "service-account-openbank-admin-ui"),
            staff + ("jti" to "unbound-key"),
            staff + ("azp" to "openbank-ops-cli"),
            staff + ("aud" to "another-service"),
            staff + ("iss" to "customer-issuer"),
            staff + ("sub" to "different-staff"),
            staff + ("sub" to "agent:test"),
            staff + ("realm_access" to mapOf("roles" to listOf("ROLE_ADMIN"))),
        )
        for (claims in variants) {
            val result = currentResource(claims).current()
            assertThat(result.status).isEqualTo(403)
            assertThat(result.hasEntity()).isFalse()
        }
        assertThat(currentResource(enabled = false).current().status).isEqualTo(403)
        assertThat(currentResource(roles = setOf("ROLE_ADMIN")).current().status).isEqualTo(403)
    }

    @Test
    fun `current evaluates ceiling revocation and expiry afresh even for admins`(): Unit = runBlocking {
        val endpoint = currentResource()
        assertThat(endpoint.current().status).isEqualTo(200)
        session.roleCeiling = """["ROLE_COMPLIANCE"]"""
        assertThat(endpoint.current().status).isEqualTo(403)
        session.roleCeiling = """["ROLE_OPERATOR"]"""
        session.clientId = "different-client"
        assertThat(endpoint.current().status).isEqualTo(403)
        session.clientId = "admin-ui"
        session.revokedAt = Instant.now(clock)
        assertThat(endpoint.current().status).isEqualTo(403)
        session.revokedAt = null
        session.expiresAt = Instant.now(clock)
        assertThat(endpoint.current().status).isEqualTo(403)
    }

    private val catalogStaff = staff + mapOf("person_id" to "test-person", "amr" to listOf("pwd", "otp"))

    @Test
    fun `admin catalog grants require both signed scopes and the requested session ceiling`(): Unit = runBlocking {
        val author = "CATALOG_SCOPE_AUTHOR"
        val publish = "CATALOG_SCOPE_PUBLISH"
        val request = CreateSessionRequest(
            roleCeiling = listOf("ROLE_OPERATOR", author, publish, "CATALOG_SCOPE_OTHER", "PENSION_LEGAL_APPROVER"),
        )
        val issuer = resource("operator", setOf("ROLE_OPERATOR", publish), sub = session.subject)
        issuer.jwt = TestJsonWebToken(catalogStaff + ("scope" to "openid catalog:author catalog:publish-extra"))
        assertThat(issuer.create(request).status).isEqualTo(201)
        session.roleCeiling = saved.single().roleCeiling
        assertThat(session.roleCeiling).isEqualTo("""["ROLE_OPERATOR","CATALOG_SCOPE_AUTHOR"]""")

        val both = catalogStaff + ("scope" to listOf("catalog:author", "catalog:publish"))
        val live = currentResource(both)
        assertThat(live.current().entity).isEqualTo(
            CurrentOperatorSession(session.id, "admin-ui", listOf(author, "ROLE_OPERATOR")),
        )
        // Scopes never enter the policy input used by general MCP tools.
        assertThat(live.callerResolver.resolveOperatorSession()?.caller?.roles).containsExactly("ROLE_OPERATOR")
        assertThat(currentResource().current().entity).isEqualTo(
            CurrentOperatorSession(session.id, "admin-ui", listOf("ROLE_OPERATOR")),
        )
        session.roleCeiling = """["ROLE_OPERATOR","CATALOG_SCOPE_PUBLISH","CATALOG_SCOPE_OTHER"]"""
        assertThat(live.current().entity).isEqualTo(
            CurrentOperatorSession(session.id, "admin-ui", listOf(publish, "ROLE_OPERATOR")),
        )
        session.roleCeiling = """["CATALOG_SCOPE_PUBLISH"]"""
        assertThat(live.current().status).isEqualTo(403)
    }

    @Test
    fun `a scope cannot open an operator session or cross a client boundary`(): Unit = runBlocking {
        val author = "CATALOG_SCOPE_AUTHOR"
        val issuer = resource("operator", setOf("ROLE_OPERATOR", author))
        issuer.jwt = TestJsonWebToken(catalogStaff + ("scope" to "catalog:author"))
        assertThat(issuer.create(CreateSessionRequest(roleCeiling = listOf(author))).status).isEqualTo(403)
        val requested = listOf("ROLE_OPERATOR", author)
        issuer.create(CreateSessionRequest(clientId = "other", roleCeiling = requested))
        issuer.jwt = TestJsonWebToken(catalogStaff + ("scope" to mapOf("catalog:author" to true)))
        issuer.create(CreateSessionRequest(roleCeiling = requested))
        issuer.jwt = TestJsonWebToken(catalogStaff + ("azp" to "other") + ("scope" to "catalog:author"))
        issuer.create(CreateSessionRequest(roleCeiling = requested))
        assertThat(saved.map { it.roleCeiling }).containsExactlyElementsOf(List(3) { """["ROLE_OPERATOR"]""" })
    }

    @Test
    fun `pension approval requires the matching office and exact scope on issuance and exchange`(): Unit = runBlocking {
        val legal = "ROLE_PENSION_LEGAL_COUNSEL"
        val owner = "ROLE_PENSION_PRODUCT_OWNER"
        val approve = "PENSION_LEGAL_APPROVER"
        val publish = "PENSION_PRODUCT_OWNER"
        val roles = setOf("ROLE_OPERATOR", legal, owner)
        val claims = catalogStaff + mapOf(
            "realm_access" to mapOf("roles" to roles.toList()),
            "scope" to "pension:legal-approve pension:product-approve",
        )
        val issuer = resource("operator", roles, sub = session.subject)
        issuer.jwt = TestJsonWebToken(claims)
        val requested = roles.toList() + listOf(approve, publish)
        issuer.create(CreateSessionRequest(roleCeiling = requested))
        session.roleCeiling = saved.single().roleCeiling
        fun grants(token: Map<String, Any?>) = currentResource(token, roles = roles)
        assertThat((grants(claims).current().entity as CurrentOperatorSession).roles)
            .containsExactlyElementsOf(requested.sorted())

        val noOffice = claims + ("realm_access" to mapOf("roles" to listOf("ROLE_OPERATOR", legal)))
        val missing = listOf(
            noOffice + ("scope" to "pension:product-approve"),
            claims - "scope",
            claims - "person_id",
            claims + ("amr" to listOf("pwd")),
        )
        for (incomplete in missing) {
            val current = grants(incomplete).current().entity as CurrentOperatorSession
            assertThat(current.roles).doesNotContain(approve, publish)
            issuer.jwt = TestJsonWebToken(incomplete)
            issuer.create(CreateSessionRequest(roleCeiling = requested))
            assertThat(saved.last().roleCeiling.split('"')).doesNotContain(approve, publish)
        }
        val narrowed = grants(noOffice).current().entity as CurrentOperatorSession
        assertThat(narrowed.roles).contains(approve).doesNotContain(publish)
    }

    @Test
    fun `issuance bounds the ceiling to the caller's own roles`(): Unit = runBlocking {
        val res = resource("jane.operator", setOf("ROLE_OPERATOR"))
            .create(CreateSessionRequest(roleCeiling = listOf("ROLE_OPERATOR", "ROLE_ADMIN")))
        assertThat(res.status).isEqualTo(201)
        assertThat(saved.single().roleCeiling).isEqualTo("[\"ROLE_OPERATOR\"]")
        assertThat(saved.single().subject).isEqualTo("11111111-1111-1111-1111-111111111111")
    }

    @Test
    fun `a ceiling entirely outside the caller's roles is refused`(): Unit = runBlocking {
        val res = resource("jane.operator", setOf("ROLE_OPERATOR"))
            .create(CreateSessionRequest(roleCeiling = listOf("ROLE_ADMIN")))
        assertThat(res.status).isEqualTo(403)
        assertThat(saved).isEmpty()
    }

    @Test
    fun `another operator cannot read or revoke a session that is not theirs`(): Unit = runBlocking {
        val foreign = AgentSessionEntity().also {
            it.id = java.util.UUID.randomUUID()
            it.subject = "someone.else"
            it.roleCeiling = "[\"ROLE_OPERATOR\"]"
            it.clientId = "admin-ui"
            it.createdAt = Instant.now(clock)
            it.expiresAt = Instant.now(clock).plusSeconds(900)
        }
        val repoWithForeign = object : AgentSessionRepository() {
            override suspend fun findById(id: java.util.UUID) = if (id == foreign.id) foreign else null
        }
        val outsider = resource("jane.operator", setOf("ROLE_OPERATOR"), repository = repoWithForeign)
        assertThat(outsider.status(foreign.id).status).isEqualTo(403)
        assertThat(outsider.revoke(foreign.id).status).isEqualTo(403)
    }

    @Test
    fun `an admin can read and revoke any session`(): Unit = runBlocking {
        val foreign = AgentSessionEntity().also {
            it.id = java.util.UUID.randomUUID()
            it.subject = "someone.else"
            it.roleCeiling = "[\"ROLE_OPERATOR\"]"
            it.clientId = "admin-ui"
            it.createdAt = Instant.now(clock)
            it.expiresAt = Instant.now(clock).plusSeconds(900)
        }
        val repoWithForeign = object : AgentSessionRepository() {
            override suspend fun findById(id: java.util.UUID) = if (id == foreign.id) foreign else null
            override suspend fun revoke(id: java.util.UUID, asOf: Instant) = id == foreign.id
        }
        val admin = McpSessionResource(repoWithForeign, clock, 15).apply {
            identity = QuarkusSecurityIdentity.builder()
                .setPrincipal { "boss.admin" }
                .addRole("ROLE_ADMIN")
                .build() as SecurityIdentity
        }
        assertThat(admin.status(foreign.id).status).isEqualTo(200)
        assertThat(admin.revoke(foreign.id).status).isEqualTo(204)
    }

    @Test
    fun `a Keycloak rename does not strand the caller's own session`(): Unit = runBlocking {
        // The session is issued before the rename...
        assertThat(
            resource("jane.operator", setOf("ROLE_OPERATOR")).create(
                CreateSessionRequest(roleCeiling = listOf("ROLE_OPERATOR")),
            ).status,
        ).isEqualTo(201)
        val session = saved.single()

        // ...and the admin then changes preferred_username. `sub` is unchanged, because Keycloak
        // guarantees it is. Keyed on the display name, `owns()` would now say "not your session"
        // and the OBO resolver would fall through to anonymous — a fail-closed
        // "Authorization unavailable" against a row that still reads live (#3182).
        val repoWithSession = object : AgentSessionRepository() {
            override suspend fun findById(id: java.util.UUID) = if (id == session.id) session else null
        }
        val renamed = resource("jane.smith", setOf("ROLE_OPERATOR"), repository = repoWithSession)

        assertThat(renamed.status(session.id).status)
            .describedAs("the same human, one Keycloak rename later, must still own their session")
            .isEqualTo(200)
    }

    @Test
    fun `a different human with the same display name does not own the session`(): Unit = runBlocking {
        // The converse, which is what keying on an immutable id actually buys: display names are
        // not unique over time, so matching on one could hand a session to the wrong person.
        assertThat(
            resource("jane.operator", setOf("ROLE_OPERATOR")).create(
                CreateSessionRequest(roleCeiling = listOf("ROLE_OPERATOR")),
            ).status,
        ).isEqualTo(201)
        val session = saved.single()
        val repoWithSession = object : AgentSessionRepository() {
            override suspend fun findById(id: java.util.UUID) = if (id == session.id) session else null
        }
        val impostor = resource(
            "jane.operator",
            setOf("ROLE_OPERATOR"),
            sub = "22222222-2222-2222-2222-222222222222",
            repository = repoWithSession,
        )

        assertThat(impostor.status(session.id).status).isEqualTo(403)
    }
}
