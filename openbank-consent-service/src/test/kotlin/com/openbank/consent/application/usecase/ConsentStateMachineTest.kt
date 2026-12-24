// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.application.usecase

import com.openbank.consent.application.port.`in`.ValidateConsentCommand
import com.openbank.consent.application.port.out.ConsentRepository
import com.openbank.consent.application.port.out.ScaChallengeClient
import com.openbank.consent.application.port.out.ScaChallengeSnapshot
import com.openbank.consent.domain.model.Consent
import com.openbank.consent.domain.model.ConsentScope
import com.openbank.consent.domain.model.ConsentStatus
import com.openbank.consent.domain.model.ConsentValidationResult
import com.openbank.consent.domain.model.GranteeType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Activation and rejection start from PENDING_SCA only. */
class ConsentStateMachineTest {

    private val consentRepository = mockk<ConsentRepository>()
    private val scaChallengeClient = mockk<ScaChallengeClient>()
    private val clock = Clock.fixed(Instant.parse("2024-01-15T10:00:00Z"), ZoneOffset.UTC)
    private val service = ConsentService(consentRepository, scaChallengeClient, clock)

    private val partyId = UUID.randomUUID()
    private val consentId = UUID.randomUUID()
    private val challengeId = UUID.randomUUID()
    private val ended = ConsentStatus.entries - ConsentStatus.PENDING_SCA - ConsentStatus.ACTIVE

    @Test
    fun `a consent that has ended is not activated`() {
        ended.forEach { status ->
            coEvery { consentRepository.findById(consentId) } returns consent(status, challengeId)

            assertThrows<ConsentNotPendingException>("$status") { activate() }
        }
        nothingWasDecided()
    }

    @Test
    fun `only a pending consent is rejected`() {
        (ended + ConsentStatus.ACTIVE).forEach { status ->
            coEvery { consentRepository.findById(consentId) } returns consent(status)

            assertThrows<ConsentNotPendingException>("$status") { reject() }
        }
        nothingWasDecided()
    }

    @Test
    fun `repeating the activation that succeeded returns it and decides nothing`() {
        val active = consent(ConsentStatus.ACTIVE, challengeId)
        coEvery { consentRepository.findById(consentId) } returns active

        assertThat(activate()).isEqualTo(active)
        nothingWasDecided()
    }

    @Test
    fun `a decision that finds the consent changed meanwhile reports the state it is in`() {
        challengeCompleted()
        coEvery { consentRepository.saveDecision(any(), any(), any()) } returns null
        val pending = consent(ConsentStatus.PENDING_SCA)

        coEvery { consentRepository.findById(consentId) } returnsMany listOf(pending, consent(ConsentStatus.REVOKED))
        assertThrows<ConsentNotPendingException> { activate() }

        coEvery { consentRepository.findById(consentId) } returnsMany listOf(pending, consent(ConsentStatus.ACTIVE))
        assertThrows<ConsentNotPendingException> { reject() }

        val sameChallenge = consent(ConsentStatus.ACTIVE, challengeId)
        coEvery { consentRepository.findById(consentId) } returnsMany listOf(pending, sameChallenge)
        assertThat(activate()).isEqualTo(sameChallenge)
    }

    @Test
    fun `the aggregate itself refuses both transitions from any other status`() {
        (ended + ConsentStatus.ACTIVE).forEach { status ->
            assertThrows<IllegalStateException> { consent(status).activate(challengeId, OffsetDateTime.now(clock)) }
            assertThrows<IllegalStateException> { consent(status).reject(OffsetDateTime.now(clock)) }
        }
    }

    @Test
    fun `a caller confined to one grantee type learns nothing about another`(): Unit = runBlocking {
        val command = ValidateConsentCommand(consentId, "someone", ConsentScope.ACCOUNTS_READ, null, GranteeType.TPP)
        coEvery { consentRepository.findById(consentId) } returns null
        val missing = service.validateConsent(command)
        coEvery { consentRepository.findById(consentId) } returns
            consent(ConsentStatus.ACTIVE).copy(granteeType = GranteeType.INTERNAL_SERVICE)

        assertThat(service.validateConsent(command)).isEqualTo(missing)
        assertThat((missing as ConsentValidationResult.Invalid).code).isEqualTo("CONSENT_NOT_FOUND")
    }

    private fun activate(): Consent = runBlocking { service.activateConsent(consentId, challengeId) }

    private fun reject(): Consent = runBlocking { service.rejectConsent(consentId, "declined") }

    private fun challengeCompleted() {
        coEvery { scaChallengeClient.getChallenge(challengeId) } returns
            ScaChallengeSnapshot(challengeId, partyId, "CONSENT_GRANT", "COMPLETED")
        coEvery { consentRepository.findActiveByGranteeAndParty(any(), any()) } returns emptyList()
    }

    private fun nothingWasDecided() = coVerify(exactly = 0) { consentRepository.saveDecision(any(), any(), any()) }

    private fun consent(status: ConsentStatus, activatedBy: UUID? = null) = Consent(
        id = consentId,
        partyId = partyId,
        granteeId = "tpp-123",
        granteeType = GranteeType.TPP,
        granteeName = "Test TPP",
        scopes = setOf(ConsentScope.ACCOUNTS_READ),
        accountIbans = null,
        status = status,
        validFrom = OffsetDateTime.now(clock),
        validTo = OffsetDateTime.now(clock).plusDays(30),
        scaSessionId = activatedBy,
        redirectUri = null,
        tppTransactionId = null,
        ipAddress = null,
        userAgent = null,
        createdAt = OffsetDateTime.now(clock),
        updatedAt = OffsetDateTime.now(clock),
    )
}
