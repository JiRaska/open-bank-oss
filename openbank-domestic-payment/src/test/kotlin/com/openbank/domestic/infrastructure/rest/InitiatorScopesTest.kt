// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.openbank.domestic.domain.model.InitiatorScope
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.security.Principal
import java.util.Optional
import java.util.UUID

/** ADR-0335 D5: who may pay from what, resolved from the authenticated principal; held to rules.yaml. */
class InitiatorScopesTest {
    private val payout = UUID.randomUUID()

    private fun identity(name: String, vararg roles: String, azp: String? = null) =
        mockk<SecurityIdentity>().also { id ->
            every { id.principal } returns mockk<JsonWebToken> {
                every { this@mockk.name } returns name
                every { subject } returns "subject"
                every { getClaim<Any?>("azp") } returns azp
                every { getClaim<Any?>("preferred_username") } returns name
            }
            every { id.hasRole(any()) } answers { firstArg<String>() in roles }
        }

    @Test
    fun `a plain principal merely NAMED like pension is not scoped to its account`() {
        val impostor = mockk<SecurityIdentity>().also { id ->
            every { id.principal } returns Principal { "service-account-openbank-pension" }
            every { id.hasRole(any()) } returns false
        }
        assertThat(InitiatorScopes(Optional.of(payout.toString())).of(impostor)).isEqualTo(InitiatorScope.Undeclared)
    }

    @Test
    fun `pension is scoped to its configured payout account, and to nothing when unconfigured`() {
        assertThat(
            InitiatorScopes(
                Optional.of(payout.toString()),
            ).of(identity("service-account-openbank-pension", "ROLE_API", azp = "openbank-pension")),
        )
            .isEqualTo(InitiatorScope.Scoped("service-account-openbank-pension", payout))
        val unconfigured = InitiatorScopes(
            Optional.empty(),
        ).of(identity("service-account-openbank-pension", "ROLE_API", azp = "openbank-pension"))
        assertThat(unconfigured.permits(payout)).isFalse()
    }

    @Test
    fun `a ROLE_API-only machine without a declaration may pay from nothing`() {
        listOf("service-account-openbank-services", "service-account-openbank-billing").forEach {
            assertThat(InitiatorScopes(Optional.of(payout.toString())).of(identity(it, "ROLE_API")))
                .isEqualTo(InitiatorScope.Undeclared)
        }
    }

    @Test
    fun `staff and the operator-role edge keep general scope`() {
        assertThat(
            InitiatorScopes(Optional.empty()).of(identity("u-op", "ROLE_OPERATOR", azp = "openbank-admin-ui")),
        ).isEqualTo(InitiatorScope.General)
        assertThat(
            InitiatorScopes(Optional.empty()).of(
                identity("service-account-openbank-edge", "ROLE_OPERATOR", azp = "openbank-edge"),
            ),
        )
            .isEqualTo(InitiatorScope.General)
    }

    @Test
    fun `psd2-service is a third-party initiator only by its verified client`() {
        val scopes = InitiatorScopes(Optional.empty())
        val name = "service-account-openbank-psd2"
        val verified = identity(name, "ROLE_API", azp = "openbank-psd2")
        val lookalike = identity(name, "ROLE_API", azp = "openbank-services")
        assertThat(scopes.of(verified)).isEqualTo(InitiatorScope.ThirdParty)
        assertThat(scopes.of(lookalike)).isEqualTo(InitiatorScope.Undeclared)
    }

    @Test
    fun `the third-party key namespace belongs to the third-party initiator alone`() {
        val key = "psd2-payment:${UUID.randomUUID()}"
        assertThat(InitiatorScope.ThirdParty.permitsKey(key)).isTrue()
        listOf("k-1", "psd2-payment:", "psd2-payment:x", "$key ", "x$key").forEach {
            assertThat(InitiatorScope.ThirdParty.permitsKey(it)).`as`(it).isFalse()
        }
        listOf(InitiatorScope.General, InitiatorScope.Scoped("p", payout), InitiatorScope.Undeclared).forEach {
            assertThat(it.permitsKey(key)).isFalse()
            assertThat(it.permitsKey(" $key")).isFalse()
            assertThat(it.permitsKey("k-1")).isTrue()
        }
    }

    @Test
    fun `spoofed names and machine staff roles grant no payment scope`() {
        val scopes = InitiatorScopes(Optional.of(payout.toString()))
        assertThat(scopes.of(identity("service-account-openbank-pension", "ROLE_API", azp = "openbank-edge")))
            .isEqualTo(InitiatorScope.Undeclared)
        assertThat(scopes.of(identity("service-account-openbank-edge", "ROLE_OPERATOR", azp = "openbank-pension")))
            .isEqualTo(InitiatorScope.Undeclared)
        assertThat(scopes.of(identity("service-account-openbank-services", "ROLE_OPERATOR", azp = "openbank-services")))
            .isEqualTo(InitiatorScope.Undeclared)
        assertThat(scopes.of(identity("u-op", "ROLE_OPERATOR", azp = "openbank-edge")))
            .isEqualTo(InitiatorScope.Undeclared)
    }

    @Test
    fun `the declared initiators match rules yaml scoped_payment_initiators for this service`() {
        val rules = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "openbank-libs/governance/rules.yaml") }.first { it.isFile }

        @Suppress("UNCHECKED_CAST")
        val declared = (
            Yaml().load<Map<String, Any>>(
                rules.readText(),
            )["scoped_payment_initiators"] as List<Map<String, Any>>
            )
            .filter { it["service"] == "openbank-domestic-payment" }
        val (thirdParty, accountBound) = declared.partition { it["principal"] == InitiatorScopes.PSD2_PRINCIPAL }
        assertThat(accountBound.associate { it["principal"] as String to it["debtor_account_config"] as String })
            .isEqualTo(InitiatorScopes.DECLARED)
        accountBound.forEach { assertThat(it["actions"] as List<*>).containsExactly("domestic-payment.create") }
        assertThat(thirdParty.single()["idempotency_key_prefix"]).isEqualTo(InitiatorScope.ThirdParty.KEY_PREFIX)
        assertThat(thirdParty.single()["actions"] as List<*>)
            .containsExactly("domestic-payment.create", "domestic-payment.read")
    }
}
