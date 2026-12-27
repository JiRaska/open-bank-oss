// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.usecase

import com.openbank.psd2.application.port.`in`.ConfirmFundsQuery
import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.ConsentSnapshot
import com.openbank.psd2.application.port.out.FundsCheckLedger
import com.openbank.psd2.application.port.out.LinkedAccount
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.ObAmount
import com.openbank.psd2.domain.model.ObBalance
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class FundsConfirmationServiceTest {
    private val accounts = mockk<AccountServiceClient>()
    private val consents = mockk<ConsentServiceClient>()
    private val checks = mockk<FundsCheckLedger>()
    private val clock = Clock.fixed(Instant.parse("2026-12-24T10:00:00Z"), ZoneOffset.UTC)
    private val service = service("true")

    private fun service(switch: String) =
        FundsConfirmationService(accounts, consents, checks, clock, FundsConfirmationSwitch(switch))

    private val account =
        LinkedAccount(UUID.randomUUID(), IBAN, PARTY, "CZK", "CURRENT", null, open = true, debitable = true)
    private val consent = ConsentSnapshot(
        consentId = CONSENT,
        partyId = PARTY,
        granteeId = TPP,
        granteeType = "TPP",
        status = "ACTIVE",
        scopes = setOf("FUNDS_CONFIRMATION"),
        accountIbans = listOf(IBAN),
        validTo = OffsetDateTime.parse("2027-06-01T00:00:00Z"),
    )

    @BeforeEach
    fun upstreams() {
        coEvery { consents.getConsent(CONSENT) } returns consent
        coEvery { consents.validateConsent(CONSENT, TPP, "FUNDS_CONFIRMATION", IBAN) } returns true
        coEvery { accounts.findByIban(IBAN) } returns account
        coEvery { accounts.getBalances(account.id) } returns
            listOf(balance("interimBooked", "900.00"), balance("interimAvailable", "100.00"))
        coEvery { checks.ask(any()) } returns true
        coEvery { checks.answer(any(), any()) } returns true
    }

    @Test
    fun `the available balance decides, not the booked one`() {
        assertThat(ask("100.00")).isTrue()
        assertThat(ask("100.01")).isFalse()
    }

    @Test
    fun `another TPP, another scope, a foreign account and a closed one are refused before the balance is read`() {
        assertRefused(tpp = "other-tpp")
        assertRefused(iban = "CZ4501000000000123456788")

        coEvery { accounts.findByIban(IBAN) } returns account.copy(open = false)
        assertRefused()
        coEvery { accounts.findByIban(IBAN) } returns account.copy(partyId = "somebody-else")
        assertRefused()
        coEvery { accounts.findByIban(IBAN) } returns account
        coEvery { consents.validateConsent(CONSENT, TPP, "FUNDS_CONFIRMATION", IBAN) } returns false
        assertRefused()

        coVerify(exactly = 0) { accounts.getBalances(any()) }
    }

    @Test
    fun `an account that cannot be debited covers nothing, and the question still counts`() {
        coEvery { accounts.findByIban(IBAN) } returns account.copy(debitable = false)

        assertThat(ask("1.00")).isFalse()
        coVerify(exactly = 1) { checks.answer(any(), false) }
        coVerify(exactly = 0) { accounts.getBalances(any()) }
    }

    @Test
    fun `an account whose standing is unknown gives no answer`() {
        coEvery { accounts.findByIban(IBAN) } returns account.copy(debitable = null)

        assertThatThrownBy { ask("1.00") }.isInstanceOf(UpstreamUnavailableException::class.java)
        coVerify(exactly = 0) { accounts.getBalances(any()) }
    }

    @Test
    fun `only the exact value true switches it on`() {
        val query = ConfirmFundsQuery(CONSENT, TPP, IBAN, ObAmount("CZK", BigDecimal.ONE))
        listOf("false", "", "TRUE", "1", "yes", " true").forEach { value ->
            assertThatThrownBy { runBlocking { service(value).fundsAvailable(query) } }
                .describedAs(value).isInstanceOf(FundsConfirmationUnavailableException::class.java)
        }
        coVerify(exactly = 0) { accounts.findByIban(any()) }
    }

    @Test
    fun `an expired consent is refused`() {
        coEvery { consents.getConsent(CONSENT) } returns consent.copy(validTo = OffsetDateTime.now(clock))

        assertThatThrownBy { ask("1.00") }.isInstanceOf(ConsentExpiredException::class.java)
    }

    @Test
    fun `past a limit the balance is not read`() {
        coEvery { checks.ask(any()) } returns false

        assertThatThrownBy { ask("1.00") }.isInstanceOf(AccessExceededException::class.java)
        coVerify(exactly = 0) { accounts.getBalances(any()) }
    }

    @Test
    fun `a limit reached meanwhile withholds yes and no alike`() {
        coEvery { checks.answer(any(), any()) } returns false

        listOf("1.00", "100.01").forEach {
            assertThatThrownBy { ask(it) }.isInstanceOf(AccessExceededException::class.java)
        }
    }

    @Test
    fun `an unknown balance is no answer`() {
        coEvery { accounts.getBalances(account.id) } returns listOf(balance("interimBooked", "900.00"))
        assertThatThrownBy { ask("1.00") }.isInstanceOf(UpstreamUnavailableException::class.java)

        coEvery { accounts.getBalances(account.id) } throws UpstreamUnavailableException("account-service")
        assertThatThrownBy { ask("1.00") }.isInstanceOf(UpstreamUnavailableException::class.java)
    }

    @Test
    fun `another currency and an amount that is no money are refused`() {
        assertThatThrownBy { ask("1.00", currency = "EUR") }.isInstanceOf(Psd2RequestFormatException::class.java)
        listOf("0", "-1.00", "1.001", "1E+200000", "1E-200000", "1000000000000000").forEach { amount ->
            assertThatThrownBy { ask(amount) }.describedAs(amount).isInstanceOf(Psd2RequestFormatException::class.java)
        }
        coVerify(exactly = 0) { checks.ask(any()) }
        listOf("1.10", "1.1000").forEach { assertThat(ask(it)).describedAs(it).isTrue() }
    }

    private fun assertRefused(tpp: String = TPP, iban: String = IBAN) {
        coEvery { accounts.findByIban(match { it != IBAN }) } returns account.copy(iban = iban)
        assertThatThrownBy { ask("1.00", tpp = tpp, iban = iban) }
            .isInstanceOf(ConsentUnauthorizedException::class.java)
    }

    private fun ask(amount: String, currency: String = "CZK", tpp: String = TPP, iban: String = IBAN): Boolean =
        runBlocking {
            service.fundsAvailable(ConfirmFundsQuery(CONSENT, tpp, iban, ObAmount(currency, BigDecimal(amount))))
        }

    private fun balance(type: String, amount: String) =
        ObBalance(ObAmount("CZK", BigDecimal(amount)), type, lastChangeDateTime = null, referenceDate = null)

    private companion object {
        const val TPP = "PSDCZ-CNB-TPP-1"
        const val PARTY = "party-1"
        const val IBAN = "CZ6508000000192000145399"
        const val CONSENT = "c0000000-0000-4000-8000-000000000001"
    }
}
