// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.infrastructure.rest

import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditResult
import com.openbank.sca.application.port.`in`.RevokeDeviceUseCase
import com.openbank.sca.application.usecase.ScaChallengeAlreadyConsumedException
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.security.Principal
import java.util.UUID

/** Spending a challenge on a revocation leaves the consume endpoint's audit event, and only then. */
class ScaResourceRevokeAuditTest {
    private val revoke = mockk<RevokeDeviceUseCase>()
    private val published = mutableListOf<AuditEvent>()
    private val party = UUID.randomUUID()
    private val challenge = UUID.randomUUID()

    private fun call(principal: String) = runBlocking {
        val resource = ScaResource(
            mockk(), mockk(), mockk(), mockk(), mockk(), revoke, mockk(), mockk(), mockk(), mockk(),
        )
        resource.identity = mockk<SecurityIdentity> {
            every { this@mockk.principal } returns Principal { principal }
            every { hasRole(any()) } returns true
        }
        resource.auditPublisher = object : AuditEventPublisher {
            override suspend fun publish(event: AuditEvent) {
                published += event
            }
        }
        resource.revoke(party, UUID.randomUUID(), challenge.toString())
    }

    @Test
    fun `a spent challenge is audited once with its spender`() {
        coEvery { revoke.revoke(any()) } returns true
        call(party.toString())
        val event = published.single()
        assertThat(event.operation).isEqualTo("scaChallenge.consume")
        assertThat(event.actorId).isEqualTo(party.toString())
        assertThat(event.actorType).isEqualTo("CUSTOMER")
        assertThat(event.resourceId).isEqualTo(party.toString())
        assertThat(event.result).isEqualTo(AuditResult.SUCCESS)
        assertThat(event.payload["challengeId"]).isEqualTo(challenge.toString())
    }

    @Test
    fun `nothing is audited when no challenge was spent`() {
        coEvery { revoke.revoke(any()) } returns false
        call(party.toString())
        call("operator")
        coEvery { revoke.revoke(any()) } throws ScaChallengeAlreadyConsumedException(challenge)
        assertThatThrownBy { call(party.toString()) }.isInstanceOf(ScaChallengeAlreadyConsumedException::class.java)
        assertThat(published).isEmpty()
    }
}
