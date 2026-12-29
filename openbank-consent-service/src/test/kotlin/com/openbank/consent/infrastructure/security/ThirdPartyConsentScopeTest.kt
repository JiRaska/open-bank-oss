// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.infrastructure.security

import com.openbank.consent.application.port.`in`.GetConsentUseCase
import com.openbank.consent.application.usecase.ConsentNotFoundException
import com.openbank.consent.domain.model.Consent
import com.openbank.consent.domain.model.ConsentScope
import com.openbank.consent.domain.model.GranteeType
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ForbiddenException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class ThirdPartyConsentScopeTest {

    private val consents = mockk<GetConsentUseCase>()
    private val consentId = UUID.randomUUID()

    private fun scopeFor(clientId: String, username: String = "service-account-$clientId"): ThirdPartyConsentScope {
        val claims = mapOf<String, Any>("azp" to clientId, "client_id" to clientId, "preferred_username" to username)
        val jwt = mockk<JsonWebToken>(relaxed = true)
        every { jwt.subject } returns UUID.randomUUID().toString()
        every { jwt.name } returns username
        every { jwt.getClaim<Any?>(any<String>()) } answers { claims[firstArg<String>()] }
        val identity = mockk<SecurityIdentity>()
        every { identity.principal } returns jwt
        return ThirdPartyConsentScope(identity, consents)
    }

    private fun stored(type: GranteeType) {
        val consent = mockk<Consent>()
        every { consent.granteeType } returns type
        coEvery { consents.getConsent(consentId) } returns consent
    }

    @Test
    fun `psd2-service sees a third-party consent and nothing else`(): Unit = runBlocking {
        val psd2 = scopeFor("openbank-psd2")
        assertThat(psd2.applies()).isTrue()

        stored(GranteeType.TPP)
        psd2.requireVisible(consentId)

        (GranteeType.entries - GranteeType.TPP).forEach { type ->
            stored(type)
            assertThrows<ConsentNotFoundException>("$type") { runBlocking { psd2.requireVisible(consentId) } }
        }
    }

    @Test
    fun `psd2-service cannot request a consent outside PSD2`() {
        val psd2 = scopeFor("openbank-psd2")

        psd2.requireGrantable(GranteeType.TPP, setOf(ConsentScope.ACCOUNTS_READ, ConsentScope.FUNDS_CONFIRMATION))

        (ConsentScope.entries - ThirdPartyConsentScope.THIRD_PARTY_SCOPES).forEach { scope ->
            assertThrows<ForbiddenException>("$scope") {
                psd2.requireGrantable(GranteeType.TPP, setOf(ConsentScope.ACCOUNTS_READ, scope))
            }
        }
        assertThrows<ForbiddenException> { psd2.requireGrantable(GranteeType.TPP, emptySet()) }
        assertThrows<ForbiddenException> {
            psd2.requireGrantable(GranteeType.INTERNAL_SERVICE, setOf(ConsentScope.ACCOUNTS_READ))
        }
        assertThrows<ForbiddenException> { psd2.requireOtherCaller() }
    }

    @Test
    fun `other callers are not confined`(): Unit = runBlocking {
        stored(GranteeType.INTERNAL_SERVICE)
        listOf(scopeFor("openbank-services"), scopeFor("openbank-edge")).forEach { other ->
            assertThat(other.applies()).isFalse()
            other.requireVisible(consentId)
            other.requireGrantable(GranteeType.INTERNAL_SERVICE, setOf(ConsentScope.MARKETING_COMMS_EMAIL))
            other.requireOtherCaller()
        }
    }
}
