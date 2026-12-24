// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.application.usecase

import com.openbank.consent.application.port.out.ConsentRepository
import com.openbank.consent.application.port.out.ScaChallengeClient
import com.openbank.consent.application.port.out.ScaChallengeSnapshot
import com.openbank.consent.domain.model.Consent
import com.openbank.consent.domain.model.ConsentScope
import com.openbank.consent.domain.model.ConsentStatus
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

/** #15016: a third-party consent is activated only by the challenge the PSU signed for it. */
class ThirdPartyConsentActivationTest {

    private val consentRepository = mockk<ConsentRepository>()
    private val scaChallengeClient = mockk<ScaChallengeClient>()
    private val fixedClock = Clock.fixed(Instant.parse("2024-01-15T10:00:00Z"), ZoneOffset.UTC)
    private val service = ConsentService(consentRepository, scaChallengeClient, fixedClock)

    private val partyId = UUID.randomUUID()
    private val consentId = UUID.randomUUID()
    private val granteeId = "tpp-123"

    private fun pendingWithChallenge(signedFor: String?, scaSessionId: UUID) {
        val pending = Consent(
            id = consentId,
            partyId = partyId,
            granteeId = granteeId,
            granteeType = GranteeType.TPP,
            granteeName = "Test TPP",
            scopes = setOf(ConsentScope.ACCOUNTS_READ),
            accountIbans = null,
            status = ConsentStatus.PENDING_SCA,
            validFrom = OffsetDateTime.now(fixedClock),
            validTo = OffsetDateTime.now(fixedClock).plusDays(30),
            scaSessionId = null,
            redirectUri = null,
            tppTransactionId = null,
            ipAddress = null,
            userAgent = null,
            createdAt = OffsetDateTime.now(fixedClock),
            updatedAt = OffsetDateTime.now(fixedClock),
        )
        coEvery { consentRepository.findById(consentId) } returns pending
        coEvery { consentRepository.findActiveByGranteeAndParty(any(), any()) } returns emptyList()
        coEvery { consentRepository.saveDecision(any(), any(), any()) } answers { firstArg() }
        coEvery { scaChallengeClient.getChallenge(scaSessionId) } returns
            ScaChallengeSnapshot(scaSessionId, partyId, "CONSENT_GRANT", "COMPLETED", signedFor)
    }

    @Test
    fun `a bound activation accepts the challenge signed for this consent`(): Unit = runBlocking {
        val sca = UUID.randomUUID()
        pendingWithChallenge("psd2-consent:$consentId", sca)

        val result = service.activateConsent(consentId, sca, requireBoundChallenge = true)

        assertThat(result.status).isEqualTo(ConsentStatus.ACTIVE)
        assertThat(result.scaSessionId).isEqualTo(sca)
    }

    @Test
    fun `a bound activation refuses a challenge that names no consent or another one`(): Unit = runBlocking {
        val others = listOf(null, "psd2-consent:${UUID.randomUUID()}", "psd2-payment:$consentId", "$consentId")
        others.forEach { signedFor ->
            val sca = UUID.randomUUID()
            pendingWithChallenge(signedFor, sca)
            assertThrows<ConsentScaChallengeMismatchException>("$signedFor") {
                runBlocking { service.activateConsent(consentId, sca, requireBoundChallenge = true) }
            }
        }
        coVerify(exactly = 0) { consentRepository.saveDecision(any(), any(), any()) }
    }

    @Test
    fun `a challenge signed for one third-party consent activates no other for any caller`(): Unit = runBlocking {
        val sca = UUID.randomUUID()
        pendingWithChallenge("psd2-consent:${UUID.randomUUID()}", sca)

        assertThrows<ConsentScaChallengeMismatchException> {
            runBlocking { service.activateConsent(consentId, sca) }
        }
        coVerify(exactly = 0) { consentRepository.saveDecision(any(), any(), any()) }
    }
}
