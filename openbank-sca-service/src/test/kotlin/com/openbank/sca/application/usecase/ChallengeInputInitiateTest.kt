// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.sca.application.port.`in`.InitiateScaCommand
import com.openbank.sca.application.port.out.ScaChallengeRepository
import com.openbank.sca.application.port.out.ScaDecisionStore
import com.openbank.sca.application.port.out.ScaIdempotencyStore
import com.openbank.sca.domain.model.DynamicLinkingData
import com.openbank.sca.domain.model.ScaChallenge
import com.openbank.sca.domain.model.ScaPurpose
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

/** Which linking data a challenge may carry: only what the signature of its purpose covers. */
class ChallengeInputInitiateTest {
    private val challenges = mutableMapOf<UUID, ScaChallenge>()
    private val keys = mutableMapOf<String, UUID>()
    private val service = ScaService(
        repository = mockk<ScaChallengeRepository> {
            coEvery { save(any()) } answers { firstArg<ScaChallenge>().also { challenges[it.id] = it } }
            coEvery { findById(any()) } answers { challenges[firstArg()] }
        },
        otpGenerator = mockk(),
        otpStore = mockk(),
        notificationDispatchGuard = mockk(relaxed = true),
        idempotencyStore = mockk<ScaIdempotencyStore> {
            coEvery { this@mockk.get(any()) } answers { keys[firstArg()]?.toString() }
            coEvery { save(any(), any(), any()) } answers { keys[firstArg()] = secondArg() }
        },
        enrolledDeviceRepository = mockk(),
        decisionStore = mockk<ScaDecisionStore> { coEvery { find(any()) } returns null },
        assertionVerifier = mockk(),
        partyTypeLookup = mockk(),
        objectMapper = ObjectMapper(),
        metrics = mockk(relaxed = true),
        idempotencyTtlSeconds = 300L,
        clock = Clock.systemUTC(),
    )
    private val party = UUID.randomUUID()
    private val sha = "a".repeat(64)
    private val requestLinked = setOf(ScaPurpose.APPROVAL, ScaPurpose.MCP_CLIENT_CONNECT)

    @Test
    fun `a purpose that does not sign an approval request may not name one`() {
        // Enumerated, so a purpose added later is covered without editing this test.
        ScaPurpose.entries.filterNot { it in requestLinked }.forEach { purpose ->
            listOf(
                linking(approvalRequestId = "request-1", payloadSha256 = sha),
                linking(approvalRequestId = "request-1"),
                linking(payloadSha256 = sha),
                linking(approvalRequestId = "request-1", reference = "request-2"),
            ).forEach { refused(purpose, it) }
        }
        assertThat(challenges).isEmpty()
    }

    @Test
    fun `a consent may repeat as approvalRequestId the reference its signature covers`() {
        val named = linking(approvalRequestId = "consent-1", reference = "consent-1")
        assertThat(initiate(ScaPurpose.CONSENT_GRANT, named).dynamicLinkingData).isEqualTo(named)

        refused(ScaPurpose.CONSENT_GRANT, named.copy(payloadSha256 = sha))
        refused(ScaPurpose.PAYMENT_INITIATION, named)
    }

    @Test
    fun `an approval may not carry a document or a card its signature does not cover`() {
        val approval = linking(approvalRequestId = "request-1", payloadSha256 = sha)
        listOf(
            approval.copy(documentSha256 = sha),
            approval.copy(ceremonyId = "ceremony"),
            approval.copy(cardId = "card"),
            approval.copy(cardAction = "CANCEL"),
        ).forEach { refused(ScaPurpose.APPROVAL, it) }
        assertThat(challenges).isEmpty()
        assertThat(initiate(ScaPurpose.APPROVAL, approval).dynamicLinkingData).isEqualTo(approval)
    }

    @Test
    fun `a payment approval names amount, currency and creditor together or not at all`() {
        val approval = linking(approvalRequestId = "request-1", payloadSha256 = sha)
        val payment = approval.copy(amount = "10.00", currency = "CZK", creditorIban = "CZ6508000000192000145399")
        listOf(
            payment.copy(amount = null),
            payment.copy(currency = null),
            payment.copy(creditorIban = null),
            approval.copy(amount = payment.amount),
            approval.copy(currency = payment.currency),
            approval.copy(creditorIban = payment.creditorIban),
        ).forEach { refused(ScaPurpose.APPROVAL, it) }
        assertThat(challenges).isEmpty()
        assertThat(initiate(ScaPurpose.APPROVAL, payment).dynamicLinkingData).isEqualTo(payment)
    }

    @Test
    fun `an approval is stored as it is signed, and the same request in another notation is one challenge`() {
        val sent = linking(approvalRequestId = "request-1", payloadSha256 = "A".repeat(64))
            .copy(amount = "1284", currency = "czk", creditorIban = "cz65 0800 0000 1920 0014 5399")
        val signed = linking(approvalRequestId = "request-1", payloadSha256 = sha)
            .copy(amount = "1284.00", currency = "CZK", creditorIban = "CZ6508000000192000145399")

        val first = initiate(ScaPurpose.APPROVAL, sent)

        assertThat(first.dynamicLinkingData).isEqualTo(signed)
        assertThat(initiate(ScaPurpose.APPROVAL, signed).id).isEqualTo(first.id)
        // Every other purpose signs the text as it was sent.
        val payment = linking().copy(amount = "1284", currency = "czk", creditorIban = "cz65 0800")
        assertThat(initiate(ScaPurpose.PAYMENT_INITIATION, payment).dynamicLinkingData).isEqualTo(payment)
    }

    @Test
    fun `an amount outside the accepted bounds is refused for an approval`() {
        listOf("1E9999", "1E-9999", "1E+19", "9".repeat(31), "1.005", "abc", "").forEach { amount ->
            refused(
                ScaPurpose.APPROVAL,
                linking(approvalRequestId = "request-1", payloadSha256 = sha)
                    .copy(amount = amount, currency = "CZK", creditorIban = "CZ6508000000192000145399"),
            )
        }
        assertThat(challenges).isEmpty()
    }

    @Test
    fun `an amount longer than any stored one is refused for every purpose`() {
        refused(ScaPurpose.PAYMENT_INITIATION, linking().copy(amount = "1".repeat(31), currency = "CZK"))
        initiate(ScaPurpose.PAYMENT_INITIATION, linking().copy(amount = "1".repeat(30), currency = "CZK"))
    }

    private fun refused(purpose: ScaPurpose, linking: DynamicLinkingData) {
        assertThatThrownBy { initiate(purpose, linking) }.`as`("$purpose $linking")
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun linking(approvalRequestId: String? = null, payloadSha256: String? = null, reference: String? = null) =
        DynamicLinkingData(
            null,
            null,
            null,
            null,
            reference,
            approvalRequestId = approvalRequestId,
            payloadSha256 = payloadSha256,
        )

    private fun initiate(purpose: ScaPurpose, linking: DynamicLinkingData): ScaChallenge = runBlocking {
        service.initiate(InitiateScaCommand(party, purpose, null, linking, null))
    }
}
