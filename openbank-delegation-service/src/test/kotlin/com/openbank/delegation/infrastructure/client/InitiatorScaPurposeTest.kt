// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.client

import com.openbank.delegation.application.port.out.InitiatorLink
import com.openbank.delegation.application.port.out.ScaVerdict
import com.openbank.delegation.domain.model.SigningAmount
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

/** Which of the initiator's own challenges count as the first signature of a held payment (#15759). */
class InitiatorScaPurposeTest {
    private val initiator = UUID.randomUUID()
    private val client = mockk<ApprovalScaRestClient>()

    private fun verdict(
        purpose: String?,
        party: UUID = initiator,
        status: String = "COMPLETED",
        consumedAt: String? = "2026-12-24T08:00:00Z",
        linking: SignedLinking? = if (purpose == "APPROVAL") VERIFIED_PAYEE else SIGNED,
        link: InitiatorLink = PAYMENT.copy(payeeVerificationRail = true),
    ): ScaVerdict = runBlocking {
        val id = UUID.randomUUID()
        coEvery { client.getChallenge(id) } returns
            ApprovalScaChallengeResponse(id, party, purpose, status, consumedAt, linking)
        RestApprovalScaVerifier(client).verifyConsumedInitiatorChallenge(id, initiator, link)
    }

    @Test
    fun `a payment challenge and one that binds the payee verification both count`() {
        assertThat(verdict("PAYMENT_INITIATION")).isEqualTo(ScaVerdict.VERIFIED)
        assertThat(verdict("APPROVAL")).isEqualTo(ScaVerdict.VERIFIED)
    }

    @Test
    fun `any other purpose, person or state is refused`() {
        assertThat(verdict("LOGIN")).isEqualTo(ScaVerdict.REFUSED)
        assertThat(verdict(null)).isEqualTo(ScaVerdict.REFUSED)
        assertThat(verdict("APPROVAL", party = UUID.randomUUID())).isEqualTo(ScaVerdict.REFUSED)
        assertThat(verdict("APPROVAL", status = "PENDING")).isEqualTo(ScaVerdict.REFUSED)
        assertThat(verdict("APPROVAL", consumedAt = null)).isEqualTo(ScaVerdict.REFUSED)
    }

    @Test
    fun `a challenge that signed another payment, or nothing, is refused`() {
        listOf(
            SignedLinking(),
            SIGNED.copy(amount = "1.00"),
            SIGNED.copy(amount = null),
            SIGNED.copy(amount = "12e4"),
            SIGNED.copy(amount = "1e999999999"),
            SIGNED.copy(currency = "EUR"),
            SIGNED.copy(currency = null),
            SIGNED.copy(creditorIban = "CZ5508000000001234567899"),
            SIGNED.copy(creditorIban = null),
            SIGNED.copy(approvalRequestId = "payee-verification:$HASH", payloadSha256 = HASH),
        ).forEach {
            assertThat(verdict("PAYMENT_INITIATION", linking = it)).`as`("$it").isEqualTo(ScaVerdict.REFUSED)
        }
    }

    @Test
    fun `an sca-service that does not report the linking yet makes the answer retryable, never accepted`() {
        assertThat(verdict("PAYMENT_INITIATION", linking = null)).isEqualTo(ScaVerdict.UNAVAILABLE)
        assertThat(verdict("PAYMENT_INITIATION", consumedAt = null, linking = null)).isEqualTo(ScaVerdict.REFUSED)
    }

    @Test
    fun `the account may be signed as the customer entered it`() {
        listOf("cz65 0800 0000 1920 0014 5399", "19-2000145399/0800").forEach {
            assertThat(verdict("PAYMENT_INITIATION", linking = SIGNED.copy(creditorIban = it))).`as`(it)
                .isEqualTo(ScaVerdict.VERIFIED)
        }
    }

    @Test
    fun `a mask is not an account, unless customer-edge resolved it from its payment session`() {
        val mask = SIGNED.copy(creditorIban = "CZ\u20265399")
        assertThat(InitiatorLinking.covers("PAYMENT_INITIATION", mask, PAYMENT)).isFalse()

        val fromSession = PAYMENT.copy(creditorFromPaymentSession = true)
        assertThat(InitiatorLinking.covers("PAYMENT_INITIATION", mask, fromSession)).isTrue()
        listOf("CZ\u20265398", "CZ\u2026", "\u2026", null).forEach {
            assertThat(InitiatorLinking.covers("PAYMENT_INITIATION", mask.copy(creditorIban = it), fromSession))
                .`as`("$it").isFalse()
        }
    }

    @Test
    fun `an approval counts only when it signed a verified payee, on a rail that verifies payees`() {
        assertThat(verdict("APPROVAL")).isEqualTo(ScaVerdict.VERIFIED)
        assertThat(verdict("APPROVAL", link = PAYMENT)).isEqualTo(ScaVerdict.REFUSED)
        assertThat(verdict("PAYMENT_INITIATION", link = PAYMENT)).isEqualTo(ScaVerdict.VERIFIED)
        listOf(
            SIGNED,
            VERIFIED_PAYEE.copy(payloadSha256 = null),
            VERIFIED_PAYEE.copy(payloadSha256 = "b".repeat(64)),
            VERIFIED_PAYEE.copy(approvalRequestId = "mcp-proposal:${UUID.randomUUID()}"),
            VERIFIED_PAYEE.copy(approvalRequestId = UUID.randomUUID().toString()),
        ).forEach { assertThat(verdict("APPROVAL", linking = it)).`as`("$it").isEqualTo(ScaVerdict.REFUSED) }
    }

    @Test
    fun `a direct debit mandate is bound by its creditor identifier and has no amount`() {
        val mandate = InitiatorLink(null, "CZ12ZZZ12345678")
        fun covers(signed: SignedLinking) = InitiatorLinking.covers("PAYMENT_INITIATION", signed, mandate)

        assertThat(covers(SignedLinking(creditorIban = "CZ12ZZZ12345678"))).isTrue()
        assertThat(covers(SignedLinking())).isFalse()
        assertThat(covers(SignedLinking(creditorIban = "CZ99ZZZ99999999"))).isFalse()
        assertThat(covers(SignedLinking("1.00", "CZK", "CZ12ZZZ12345678"))).isFalse()
    }

    private companion object {
        val HASH = "a".repeat(64)
        val PAYMENT = InitiatorLink(SigningAmount(BigDecimal("120000.00"), "CZK"), "CZ6508000000192000145399")
        val SIGNED = SignedLinking("120000", "CZK", "CZ6508000000192000145399")
        val VERIFIED_PAYEE = SIGNED.copy(approvalRequestId = "payee-verification:$HASH", payloadSha256 = HASH)
    }
}
