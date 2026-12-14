// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.`in`.OpenAccountCommand
import com.openbank.account.application.port.out.AccountRepository
import com.openbank.account.application.port.out.AccountSanctionsScreeningPort
import com.openbank.account.application.port.out.CatalogProduct
import com.openbank.account.application.port.out.DirectoryParty
import com.openbank.account.application.port.out.PartyDirectoryPort
import com.openbank.account.application.port.out.PassportCommitment
import com.openbank.account.application.port.out.PassportIntent
import com.openbank.account.application.port.out.PassportOpeningDraft
import com.openbank.account.application.port.out.PassportOpeningJob
import com.openbank.account.application.port.out.PassportOperation
import com.openbank.account.application.port.out.ProductCatalogPort
import com.openbank.account.application.port.out.ProductLookupResult
import com.openbank.account.application.port.out.PublishedRevision
import com.openbank.account.application.port.out.RevisionResolution
import com.openbank.account.application.port.out.SanctionsEntityType
import com.openbank.account.application.port.out.SanctionsScreenResult
import com.openbank.account.domain.model.Account
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.AccountType
import com.openbank.account.domain.model.ProductRevisionPin
import com.openbank.libs.domain.account.Iban
import com.openbank.libs.domain.event.DomainEvent
import com.openbank.libs.domain.money.CurrencyCode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class PassportAccountRecoveryTest {
    private val repo = mockk<AccountRepository>()
    private val passport = mockk<PassportCommitment>()
    private val parties = mockk<PartyDirectoryPort>()
    private val pinning = mockk<ProductCatalogPort>()
    private val screening = mockk<AccountSanctionsScreeningPort>()
    private val iban = Iban.of("CZ6508000000192000145399")
    private val now = Instant.parse("2026-11-15T12:00:00Z")
    private val product = UUID.randomUUID()
    private val party = UUID.randomUUID()
    private val grant = UUID.randomUUID()
    private val offering = UUID.randomUUID()
    private val revision = UUID.randomUUID()
    private val binding = "a".repeat(64)
    private val prepared = mutableMapOf<String, PassportIntent>()
    private val context = com.openbank.account.domain.model.AccountBookingContext(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "AT",
        "BRANCH",
    )
    private val consumed = mutableListOf<PassportIntent>()
    private val pin = ProductRevisionPin(offering, "CURRENT", revision, 1, null, null, null, now)

    init {
        coEvery { passport.bookingContext(any()) } returns context
        coEvery { passport.find(any()) } answers { prepared[firstArg()] }
        coEvery { passport.prepare(any()) } answers {
            val intent = firstArg<PassportIntent>()
            prepared.getOrPut(intent.key) { intent }
        }
        coEvery { passport.stageOpening(any(), any()) } returns Unit
        coEvery { passport.admit(any()) } answers { consumed += firstArg<PassportIntent>() }
        coEvery { screening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        coEvery { pinning.findById(product) } returns
            ProductLookupResult.Found(CatalogProduct(product, "CURRENT", "ACTIVE", "CZK"))
        coEvery { pinning.resolvePublishedRevision(product, now) } returns
            RevisionResolution.Published(PublishedRevision(revision, offering, 1, null, null, null))
    }

    @Test
    fun `opening resumes the same admitted intent after failure before the account write`() {
        val command = OpenAccountCommand(
            idempotencyKey = "synthetic-opening",
            requestHash = binding,
            partyId = party,
            productId = product,
            accountType = AccountType.CURRENT,
            currency = CurrencyCode.of("CZK"),
            requestedBy = UUID.randomUUID(),
            legalName = "Synthetic Applicant",
            passportGrantId = grant,
        )
        coEvery { repo.findByIdempotencyKey(any()) } returns null
        coEvery { repo.existsByIban(iban) } returns false
        coEvery { repo.saveNewAccount(any(), any(), any(), any(), any()) } throws InterruptedWrite()

        assertThrows(InterruptedWrite::class.java) { runBlocking { service().openAccount(command) } }
        val first = consumed.single()
        coEvery { repo.saveNewAccount(any(), any(), any(), any(), any()) } answers { firstArg() }

        val opened = runBlocking { service().openAccount(command) }
        assertEquals(context, opened.bookingContext)
        assertEquals(first.accountId, opened.id)
        assertEquals(AccountStatus.PENDING_ACTIVATION, opened.status)
        assertEquals(first.pin, opened.productRevisionPin)
        assertEquals(listOf(first, first), consumed)
        coVerify(exactly = 1) { pinning.resolvePublishedRevision(any(), any()) }
    }

    @Test
    fun `activation resumes the same admitted intent and commits its event with the write`() {
        val pending = Account(
            id = UUID.randomUUID(),
            accountNumber = iban,
            accountType = AccountType.CURRENT,
            partyId = party,
            productId = product,
            currency = CurrencyCode.of("CZK"),
            status = AccountStatus.PENDING_ACTIVATION,
            openedAt = now,
            closedAt = null,
            version = 0,
            productRevisionPin = pin,
            bookingContext = context,
        )
        val opening = PassportIntent(
            "OPEN:test",
            UUID.randomUUID(),
            pending.id,
            grant,
            party,
            PassportOperation.OPEN,
            binding,
            pin,
        )
        coEvery { passport.openingFor(pending.id) } returns opening
        coEvery { repo.findById(pending.id) } returns pending
        coEvery { repo.update(any(), any()) } throws InterruptedWrite()

        assertThrows(InterruptedWrite::class.java) { runBlocking { service().activateAccount(pending.id) } }
        val first = consumed.single()
        coEvery { repo.update(any(), any()) } answers {
            val committed = firstArg<Account>().copy(version = 1)
            val event = checkNotNull(secondArg<((Account) -> DomainEvent)?>())
            assertEquals("AccountStatusChanged", event(committed).eventType)
            committed
        }

        assertEquals(AccountStatus.ACTIVE, runBlocking { service().activateAccount(pending.id) }.status)
        assertEquals(listOf(first, first), consumed)
    }

    @Test
    fun `recovery does not consume a permit when fresh sanctions screening blocks`() {
        val job = unconsumedOpening()
        val intent = job.intent
        coEvery { passport.hasReceipt(intent) } returns false
        coEvery { parties.find(party) } returns DirectoryParty(party, "INDIVIDUAL", "ACTIVE", "Synthetic Applicant")
        coEvery { screening.screen(any(), any(), any()) } returns SanctionsScreenResult("HIT", 1.0, null)

        assertEquals(
            PassportOpeningRecoveryResult.HELD,
            runBlocking { service().recoverPassportOpening(job) },
        )

        coVerify(exactly = 1) {
            screening.screen(
                "Synthetic Applicant",
                match { it.startsWith("passport-recovery:") },
                party.toString(),
            )
        }
        coVerify(exactly = 0) { passport.admit(any()) }
        coVerify(exactly = 0) { repo.saveNewAccount(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `recovery screens the registered company before admitting and persisting the opening`() {
        val job = unconsumedOpening()
        coEvery { passport.hasReceipt(job.intent) } returns false
        coEvery { parties.find(party) } returns DirectoryParty(party, "COMPANY", "ACTIVE", "Synthetic Company")
        coEvery {
            screening.screen("Synthetic Company", any(), party.toString(), SanctionsEntityType.ORGANIZATION)
        } returns SanctionsScreenResult("WHITELISTED", 0.0, null)
        coEvery { repo.saveNewAccount(any(), any(), any(), any(), any()) } answers { firstArg() }

        assertEquals(
            PassportOpeningRecoveryResult.COMMITTED,
            runBlocking { service().recoverPassportOpening(job) },
        )

        coVerifyOrder {
            screening.screen(
                "Synthetic Company",
                match { it.startsWith("passport-recovery:") },
                party.toString(),
                SanctionsEntityType.ORGANIZATION,
            )
            passport.admit(job.intent)
            repo.saveNewAccount(
                match { it.id == job.intent.accountId && it.sanctionsStatus == "WHITELISTED" },
                any(),
                "synthetic",
                binding,
                any(),
            )
        }
    }

    @Test
    fun `activation refuses a different establishment before changing the account`() {
        val account = Account(
            UUID.randomUUID(), iban, AccountType.CURRENT, party, product, CurrencyCode.of("CZK"),
            AccountStatus.PENDING_ACTIVATION, openedAt = now, closedAt = null, version = 0,
            productRevisionPin = pin, bookingContext = context,
        )
        val opening = PassportIntent(
            "OPEN:synthetic",
            UUID.randomUUID(),
            account.id,
            grant,
            party,
            PassportOperation.OPEN,
            binding,
            pin,
        )
        coEvery { repo.findById(account.id) } returns account
        coEvery { passport.openingFor(account.id) } returns opening
        coEvery { passport.bookingContext(any()) } returns context.copy(establishmentId = UUID.randomUUID())
        assertThrows(IllegalStateException::class.java) { runBlocking { service().activateAccount(account.id) } }
        coVerify(exactly = 0) { repo.update(any(), any()) }
    }

    private fun unconsumedOpening(): PassportOpeningJob {
        val intent = PassportIntent(
            "OPEN:synthetic",
            UUID.randomUUID(),
            UUID.randomUUID(),
            grant,
            party,
            PassportOperation.OPEN,
            binding,
            pin,
        )
        val draft =
            PassportOpeningDraft(iban.value, product, AccountType.CURRENT, "CZK", now, "CLEAR", null, null, null)
        return PassportOpeningJob(intent, draft)
    }

    private fun service() = AccountService(
        repo,
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk<IbanGenerator>().also { every { it.generate(any()) } returns iban },
        mockk(relaxed = true),
        screening,
        ProductRevisionPinning(pinning) {},
        mockk(relaxed = true),
        Clock.fixed(now, ZoneOffset.UTC),
        mockk(relaxed = true),
        passport,
        parties,
    ).also { it.irOpening = ProductIrOpeningDecision.LegacyDecides }

    private class InterruptedWrite : RuntimeException()
}
