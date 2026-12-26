// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.usecase

import com.openbank.psd2.application.port.`in`.GetAccountsQuery
import com.openbank.psd2.application.port.`in`.GetBalancesQuery
import com.openbank.psd2.application.port.`in`.GetTransactionsQuery
import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.AisAccess
import com.openbank.psd2.application.port.out.AisAccessLedger
import com.openbank.psd2.application.port.out.AisPage
import com.openbank.psd2.application.port.out.AisPageOwner
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.ConsentSnapshot
import com.openbank.psd2.application.port.out.LinkedAccount
import com.openbank.psd2.application.port.out.TransactionHistoryClient
import com.openbank.psd2.application.port.out.TransactionSlice
import com.openbank.psd2.application.port.out.TransactionWindow
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.BookingStatus
import com.openbank.psd2.domain.model.ObAmount
import com.openbank.psd2.domain.model.ObBalance
import com.openbank.psd2.domain.model.ObTransaction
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
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class AccountInformationServiceTest {

    private val now = Instant.parse("2026-01-15T10:00:00Z")
    private val accounts = mockk<AccountServiceClient>()
    private val history = mockk<TransactionHistoryClient>()
    private val consents = mockk<ConsentServiceClient>()
    private val ledger = mockk<AisAccessLedger>(relaxUnitFun = true)
    private val service =
        AccountInformationService(accounts, history, consents, ledger, Clock.fixed(now, ZoneOffset.UTC))

    @BeforeEach
    fun consentedAccount() {
        givenConsent(consent())
        coEvery { consents.validateConsent(any(), any(), any(), any()) } returns true
        coEvery { accounts.findById(ACCOUNT) } returns account()
        coEvery { accounts.findByIban(IBAN) } returns account()
        coEvery { accounts.getBalances(ACCOUNT) } returns listOf(BALANCE)
        coEvery { ledger.tryRecord(any(), any()) } returns ACCESS
    }

    @Test
    fun `lists exactly the consented accounts of the consenting party`(): Unit = runBlocking {
        val closed = account().copy(id = UUID.randomUUID(), iban = "CZ-CLOSED", open = false)
        val foreign = account().copy(id = UUID.randomUUID(), iban = "CZ-FOREIGN", partyId = "somebody-else")
        givenConsent(consent().copy(accountIbans = listOf(IBAN, IBAN, "CZ-CLOSED", "CZ-FOREIGN", "CZ-GONE")))
        coEvery { accounts.findByIban("CZ-CLOSED") } returns closed
        coEvery { accounts.findByIban("CZ-FOREIGN") } returns foreign
        coEvery { accounts.findByIban("CZ-GONE") } returns null

        val listed = service.getAccounts(GetAccountsQuery(CONSENT, TPP))

        assertThat(listed.map { it.resourceId to it.iban }).containsExactly(ACCOUNT.toString() to IBAN)
        assertThat(listed.single().cashAccountType).isEqualTo("CACC")
        assertThat(listed.single().ownerName).isNull()
        coVerify { consents.validateConsent(CONSENT, TPP, "ACCOUNTS_READ", null) }
    }

    @Test
    fun `a consent that names no account discloses no account`(): Unit = runBlocking {
        givenConsent(consent().copy(accountIbans = emptyList()))

        assertThat(service.getAccounts(GetAccountsQuery(CONSENT, TPP))).isEmpty()
    }

    @Test
    fun `another TPP's consent, an unknown consent and a malformed id get one and the same refusal`() {
        val refusals = listOf(
            { givenConsent(consent().copy(granteeId = "OTHER-TPP")) } to CONSENT,
            { givenConsent(consent().copy(granteeType = "CUSTOMER_AGENT")) } to CONSENT,
            { coEvery { consents.getConsent(CONSENT) } returns null } to CONSENT,
            { givenConsent(consent()) } to "../../accounts",
        ).map { (arrange, consentId) ->
            arrange()
            runCatching { runBlocking { service.getBalances(GetBalancesQuery(consentId, TPP, "$ACCOUNT")) } }
                .exceptionOrNull()
        }

        assertThat(refusals).allSatisfy { assertThat(it).isInstanceOf(ConsentUnauthorizedException::class.java) }
        assertThat(refusals.map { it?.message }.distinct()).hasSize(1)
        nothingRead()
    }

    @Test
    fun `an expired consent is refused, by status and by date`() {
        listOf(
            consent().copy(status = "EXPIRED"),
            // consent-service may not have swept it yet: the date decides on its own.
            consent().copy(validTo = OffsetDateTime.ofInstant(now, ZoneOffset.UTC)),
        ).forEach { expired ->
            givenConsent(expired)
            assertThatThrownBy { runBlocking { service.getBalances(balances()) } }
                .isInstanceOf(ConsentExpiredException::class.java)
        }
        nothingRead()
    }

    @Test
    fun `a consent the PSU has not confirmed, revoked or rejected is refused`() {
        listOf("PENDING_SCA", "REVOKED", "REJECTED", "SUPERSEDED", "SOMETHING_NEW").forEach { status ->
            givenConsent(consent().copy(status = status))
            assertThatThrownBy { runBlocking { service.getTransactions(transactions()) } }
                .isInstanceOf(ConsentUnauthorizedException::class.java)
        }
        nothingRead()
    }

    @Test
    fun `an account outside the consent is refused before anything is read`() {
        val outside = UUID.randomUUID()
        val refused = listOf(
            account().copy(id = outside, iban = "CZ-NOT-CONSENTED"),
            account().copy(id = outside, partyId = "somebody-else"),
            account().copy(id = outside, open = false),
            null,
        ).map { found ->
            coEvery { accounts.findById(outside) } returns found
            runCatching { runBlocking { service.getBalances(balances("$outside")) } }.exceptionOrNull()
        } + runCatching { runBlocking { service.getBalances(balances("not-a-uuid")) } }.exceptionOrNull()

        assertThat(refused).allSatisfy { assertThat(it).isInstanceOf(ConsentUnauthorizedException::class.java) }
        assertThat(refused.map { it?.message }.distinct()).hasSize(1)
        nothingRead()
    }

    @Test
    fun `consent-service decides the permission for the concrete IBAN`() {
        coEvery { consents.validateConsent(CONSENT, TPP, "TRANSACTIONS_READ", IBAN) } returns false

        assertThatThrownBy { runBlocking { service.getTransactions(transactions()) } }
            .isInstanceOf(ConsentUnauthorizedException::class.java)
        nothingRead()

        assertThat(runBlocking { service.getBalances(balances()) }.iban).isEqualTo(IBAN)
        coVerify { consents.validateConsent(CONSENT, TPP, "BALANCES_READ", IBAN) }
    }

    @Test
    fun `the fifth access of the day is refused and reads nothing`() {
        coEvery { ledger.tryRecord(match { !it.psuPresent }, 4) } returns null

        assertThatThrownBy { runBlocking { service.getBalances(balances()) } }
            .isInstanceOf(AccessExceededException::class.java)
        coVerify(exactly = 0) { accounts.getBalances(any()) }
    }

    @Test
    fun `claiming that the PSU is present meets a ceiling of its own`() {
        coEvery { ledger.tryRecord(match { it.psuPresent }, 100) } returns null

        assertThatThrownBy { runBlocking { service.getBalances(balances().copy(psuPresent = true)) } }
            .isInstanceOf(AccessExceededException::class.java)
        coVerify(exactly = 0) { accounts.getBalances(any()) }
    }

    @Test
    fun `each resource is counted on its own and PSU presence is passed on`(): Unit = runBlocking {
        service.getAccounts(GetAccountsQuery(CONSENT, TPP, psuPresent = true))
        service.getBalances(balances())

        coVerify { ledger.tryRecord(AisAccess(UUID.fromString(CONSENT), TPP, "accounts", true), 100) }
        coVerify { ledger.tryRecord(AisAccess(UUID.fromString(CONSENT), TPP, "balances:$ACCOUNT", false), 4) }
    }

    @Test
    fun `an upstream outage is never an empty answer and gives the access back`() {
        coEvery { accounts.getBalances(ACCOUNT) } throws UpstreamUnavailableException("account-service")

        assertThatThrownBy { runBlocking { service.getBalances(balances()) } }
            .isInstanceOf(UpstreamUnavailableException::class.java)
        coVerify(exactly = 1) { ledger.release(ACCESS) }
    }

    @Test
    fun `a delivered answer keeps its access`(): Unit = runBlocking {
        service.getBalances(balances())

        coVerify(exactly = 0) { ledger.release(any()) }
    }

    @Test
    fun `a full page continues with a cursor bound to the consent and account`(): Unit = runBlocking {
        val window = TransactionWindow(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31), BookingStatus.BOTH, 2)
        coEvery { history.getTransactions(ACCOUNT, window) } returns
            TransactionSlice(listOf(entry("1", "BOOKED"), entry("2", "PENDING")), hasMore = true, oldest = now)
        coEvery { ledger.openPage(any()) } returns CURSOR

        val page = service.getTransactions(
            transactions().copy(
                dateFrom = window.dateFrom,
                dateTo = window.dateTo,
                bookingStatus = BookingStatus.BOTH,
                limit = 2,
            ),
        )

        assertThat(page.iban).isEqualTo(IBAN)
        assertThat(page.booked.map { it.transactionId }).containsExactly("1")
        assertThat(page.pending.map { it.transactionId }).containsExactly("2")
        assertThat(page.nextCursor).isEqualTo("$CURSOR")
        coVerify { ledger.openPage(AisPage(OWNER, window.copy(offset = 2, notAfter = now))) }
    }

    @Test
    fun `a continuation is not a new access and reads only the stored window`(): Unit = runBlocking {
        val stored = TransactionWindow(null, LocalDate.of(2026, 1, 31), BookingStatus.BOOKED, 2, offset = 2)
        coEvery { ledger.claimPage(CURSOR, OWNER) } returns AisPage(OWNER, stored, EXPIRY)
        coEvery { history.getTransactions(ACCOUNT, stored) } returns TransactionSlice(emptyList(), hasMore = false)

        // The request asks for a different range; the cursor's own window must win.
        val page = service.getTransactions(
            transactions().copy(afterCursor = "$CURSOR", dateFrom = LocalDate.of(1990, 1, 1), limit = 200),
        )

        assertThat(page.nextCursor).isNull()
        coVerify(exactly = 0) { ledger.tryRecord(any(), any()) }
        coVerify(exactly = 1) { history.getTransactions(ACCOUNT, stored) }
    }

    @Test
    fun `paging keeps the expiry and the mark of the list it belongs to`(): Unit = runBlocking {
        val mark = now.minusSeconds(60)
        val stored = TransactionWindow(null, null, BookingStatus.BOTH, 2, offset = 2, notAfter = mark)
        coEvery { ledger.claimPage(CURSOR, OWNER) } returns AisPage(OWNER, stored, EXPIRY)
        coEvery { ledger.openPage(any()) } returns UUID.randomUUID()

        // A page of rows newer than the list must not move the mark forward.
        coEvery { history.getTransactions(ACCOUNT, stored) } returns
            TransactionSlice(emptyList(), hasMore = true, oldest = now)
        service.getTransactions(transactions().copy(afterCursor = "$CURSOR"))

        coVerify { ledger.openPage(AisPage(OWNER, stored.copy(offset = 4, notAfter = mark), EXPIRY)) }
        coVerify(exactly = 0) { ledger.restorePage(any(), any()) }
    }

    @Test
    fun `a continuation that failed gives its cursor back with the original expiry`() {
        val claimed = AisPage(OWNER, TransactionWindow(null, null, BookingStatus.BOTH, 2, offset = 2), EXPIRY)
        coEvery { ledger.claimPage(CURSOR, OWNER) } returns claimed
        coEvery { history.getTransactions(any(), any()) } throws UpstreamUnavailableException("transaction-service")

        assertThatThrownBy { runBlocking { service.getTransactions(transactions().copy(afterCursor = "$CURSOR")) } }
            .isInstanceOf(UpstreamUnavailableException::class.java)
        coVerify(exactly = 1) { ledger.restorePage(CURSOR, claimed) }
    }

    @Test
    fun `an unknown, foreign or malformed cursor is a format error`() {
        coEvery { ledger.claimPage(any(), any()) } returns null

        listOf("$CURSOR", "200").forEach { cursor ->
            assertThatThrownBy { runBlocking { service.getTransactions(transactions().copy(afterCursor = cursor)) } }
                .isInstanceOf(Psd2RequestFormatException::class.java)
        }
        nothingRead()
    }

    @Test
    fun `impossible windows are format errors and use up no access`() {
        listOf(
            transactions().copy(limit = 0),
            transactions().copy(limit = 201),
            transactions().copy(dateFrom = LocalDate.of(2026, 1, 2), dateTo = LocalDate.of(2026, 1, 1)),
        ).forEach { query ->
            assertThatThrownBy { runBlocking { service.getTransactions(query) } }
                .isInstanceOf(Psd2RequestFormatException::class.java)
        }
        coVerify(exactly = 0) { ledger.tryRecord(any(), any()) }
    }

    private fun nothingRead() {
        coVerify(exactly = 0) { ledger.tryRecord(any(), any()) }
        coVerify(exactly = 0) { accounts.getBalances(any()) }
        coVerify(exactly = 0) { history.getTransactions(any(), any()) }
    }

    private fun givenConsent(consent: ConsentSnapshot) {
        coEvery { consents.getConsent(CONSENT) } returns consent
    }

    private fun balances(accountId: String = "$ACCOUNT") = GetBalancesQuery(CONSENT, TPP, accountId)

    @Test
    fun `a date more than ten years back or one year ahead is refused before an access is counted`() {
        listOf(
            transactions().copy(dateFrom = LocalDate.of(2016, 1, 14)),
            transactions().copy(dateTo = LocalDate.of(2027, 1, 16)),
            transactions().copy(dateFrom = LocalDate.MAX),
            transactions().copy(dateTo = LocalDate.MIN),
        ).forEach { query ->
            assertThatThrownBy { runBlocking { service.getTransactions(query) } }
                .describedAs("%s", query)
                .isInstanceOf(Psd2RequestFormatException::class.java)
        }
        nothingRead()
    }

    @Test
    fun `the first and the last allowed date are accepted`(): Unit = runBlocking {
        coEvery { history.getTransactions(any(), any()) } returns TransactionSlice(emptyList(), hasMore = false)

        val edges = transactions().copy(dateFrom = LocalDate.of(2016, 1, 15), dateTo = LocalDate.of(2027, 1, 15))

        assertThat(service.getTransactions(edges).booked).isEmpty()
    }

    private fun transactions() =
        GetTransactionsQuery(CONSENT, TPP, "$ACCOUNT", null, null, BookingStatus.BOOKED, limit = 50)

    private fun consent() = ConsentSnapshot(
        consentId = CONSENT,
        partyId = PARTY,
        granteeId = TPP,
        granteeType = "TPP",
        status = "ACTIVE",
        scopes = setOf("ACCOUNTS_READ", "BALANCES_READ", "TRANSACTIONS_READ"),
        accountIbans = listOf(IBAN),
        validTo = OffsetDateTime.ofInstant(now.plusSeconds(1), ZoneOffset.UTC),
    )

    private fun account() = LinkedAccount(ACCOUNT, IBAN, PARTY, "CZK", "CURRENT", "Main", open = true)

    private fun entry(id: String, status: String) = ObTransaction(
        id, null, null, null, ObAmount("CZK", BigDecimal.ONE), null, null, null, null, null, null, status,
    )

    private companion object {
        const val CONSENT = "11111111-1111-4111-8111-111111111111"
        const val TPP = "PSDCZ-CNB-TPP-1"
        const val PARTY = "22222222-2222-4222-8222-222222222222"
        const val IBAN = "CZ6508000000192000145399"
        val ACCOUNT: UUID = UUID.fromString("33333333-3333-4333-8333-333333333333")
        val ACCESS: UUID = UUID.fromString("44444444-4444-4444-8444-444444444444")
        val CURSOR: UUID = UUID.fromString("55555555-5555-4555-8555-555555555555")
        val OWNER = AisPageOwner(UUID.fromString(CONSENT), TPP, ACCOUNT)
        val EXPIRY: OffsetDateTime = OffsetDateTime.parse("2026-01-15T10:15:00Z")
        val BALANCE = ObBalance(ObAmount("CZK", BigDecimal.TEN), "interimBooked", null, null)
    }
}
