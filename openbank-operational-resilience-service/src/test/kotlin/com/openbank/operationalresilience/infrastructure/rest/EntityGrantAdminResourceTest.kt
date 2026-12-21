// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.rest

import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.operationalresilience.infrastructure.security.EntityGrantAdministration
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.time.Instant

class EntityGrantAdminResourceTest {
    @Test
    fun `missing strong authentication prevents proposal before database access`(): Unit = runBlocking {
        val jwt = mockk<JsonWebToken>()
        every { jwt.subject } returns "staff-subject"
        every { jwt.name } returns "staff-user"
        every { jwt.getClaim<Any?>("azp") } returns "openbank-admin-ui"
        every { jwt.getClaim<Any?>("preferred_username") } returns "staff-user"
        every { jwt.getClaim<Any?>("person_id") } returns "staff-person"
        every { jwt.getClaim<Any?>("amr") } returns listOf("pwd")
        val identity = mockk<SecurityIdentity>()
        every { identity.principal } returns jwt
        every { identity.isAnonymous } returns false
        val pdp = mockk<PolicyDecisionPoint>()
        coEvery { pdp.allow(any()) } returns AuthzDecision(true)
        val administration = mockk<EntityGrantAdministration>()
        val resource = EntityGrantAdminResource(identity, pdp, administration)
        val request = EntityGrantRequest("subject", "entity", Instant.now(), Instant.now().plusSeconds(3600), "reason")

        val outcome = runCatching { resource.propose(request) }

        assertThat(outcome.exceptionOrNull()).isInstanceOf(AccessDenied::class.java)
        coVerify(exactly = 0) { administration.propose(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { pdp.allow(any()) }
    }
}
