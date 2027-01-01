// SPDX-License-Identifier: Apache-2.0
package com.openbank.libs.authz

import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.ForbiddenException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test

class ApprovalTenantTest {
    private fun staff(claim: Any?, client: String = "openbank-admin-ui", person: String? = "p1"): SecurityIdentity {
        val token = mockk<JsonWebToken>(relaxed = true) {
            every { name } returns "checker"
            every { subject } returns "checker-subject"
            every { getClaim<Any?>(any<String>()) } returns null
            every { getClaim<Any?>("preferred_username") } returns "checker"
            every { getClaim<Any?>("azp") } returns client
            every { getClaim<Any?>("person_id") } returns person
            every { getClaim<Any?>("tenant") } returns claim
        }
        return mockk { every { principal } returns token }
    }

    private fun lookup(owner: String?): Instance<ResourceTenantResolver> = mockk {
        every { isResolvable } returns true
        every { get() } returns ResourceTenantResolver { _, id -> owner.takeIf { id == "stored-id" } }
    }

    private val request = AuthzQuery(
        principal = Principal("user", "HUMAN", listOf("ROLE_OPERATOR"), serviceAccount = false),
        action = "transaction.approval.decide",
        resource = ResourceRef("transaction", "stored-id"),
        attributes = mapOf("tenant" to "untrusted"),
    )

    @Test
    fun `only the two resource-scoped verbs send both tenant facts`(): Unit = runBlocking {
        for (command in listOf(request.action, "sctInstPayment.recall")) {
            val result = ApprovalTenant.bind(request.copy(action = command), staff("bank-a"), lookup("bank-a"))
            assertThat(result.principal.attributes["tenant"]).isEqualTo("bank-a")
            assertThat(result.resource?.tenant).isEqualTo("bank-a")
            assertThat(result.principal.roles).isEqualTo(request.principal.roles)
        }
        val unrelated = request.copy(action = "transaction.reverse")
        assertThat(ApprovalTenant.bind(unrelated, staff("bank-a"), lookup("bank-a"))).isSameAs(unrelated)
    }

    @Test
    fun `missing legacy cross-tenant malformed machine and unresolved context all deny`() {
        val identities = listOf(
            staff(null),
            staff(""),
            staff(" a"),
            staff(listOf("a")),
            staff("a", "m2m"),
            staff("a", person = null),
        )
        identities.forEach { actor ->
            assertThatThrownBy { runBlocking { ApprovalTenant.bind(request, actor, lookup("a")) } }
                .isInstanceOf(ForbiddenException::class.java)
        }
        for (resolver in listOf(null, lookup(null), lookup("b"))) {
            assertThatThrownBy { runBlocking { ApprovalTenant.bind(request, staff("a"), resolver) } }
                .isInstanceOf(ForbiddenException::class.java)
        }
        val machine = request.copy(principal = request.principal.copy(serviceAccount = true))
        assertThatThrownBy { runBlocking { ApprovalTenant.bind(machine, staff("a"), lookup("a")) } }
            .isInstanceOf(ForbiddenException::class.java)
    }
}
