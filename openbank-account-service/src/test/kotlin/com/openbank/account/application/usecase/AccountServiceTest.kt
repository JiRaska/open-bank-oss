// SPDX-License-Identifier: Apache-2.0\n// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.\n// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.\n
package com.openbank.account.application.usecase

import com.openbank.account.application.port.`in`.CloseAccountCommand
import com.openbank.account.application.port.`in`.FreezeAccountCommand
import com.openbank.account.application.port.`in`.ListAccountsQuery
import com.openbank.account.application.port.`in`.ListActiveAccountsQuery
import com.openbank.account.application.port.`in`.OpenAccountCommand
import com.openbank.account.application.port.`in`.SearchAccountsQuery
import com.openbank.account.application.port.`in`.UnfreezeAccountCommand
import com.openbank.account.application.port.out.AccountEventPublisher
import com.openbank.account.application.port.out.AccountRepository
import com.openbank.account.application.port.out.AccountSanctionsScreeningPort
import com.openbank.account.application.port.out.AccountScreeningUnavailableException
import com.openbank.account.application.port.out.BalanceQueryPort
import com.openbank.account.application.port.out.CatalogProduct
import com.openbank.account.application.port.out.CurrencyPocketRepository
import com.openbank.account.application.port.out.NotificationRequestPort
import com.openbank.account.application.port.out.PassportCommitment
import com.openbank.account.application.port.out.PinOutcome
import com.openbank.account.application.port.out.ProductCatalogPort
import com.openbank.account.application.port.out.ProductLookupResult
import com.openbank.account.application.port.out.ProductRevisionPinMetrics
import com.openbank.account.application.port.out.PublishedRevision
import com.openbank.account.application.port.out.RevisionResolution
import com.openbank.account.application.port.out.SanctionsScreenResult
import com.openbank.account.domain.event.AccountCreatedEvent
import com.openbank.account.domain.model.Account
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.AccountType
import com.openbank.libs.api.pagination.CursorEncoder
import com.openbank.libs.domain.account.Iban
import com.openbank.libs.domain.event.DomainEvent
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.observability.DomainMetrics
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@Suppress("LargeClass")
class AccountServiceTest {

    private lateinit var accountRepository: AccountRepository
    private lateinit var balancePort: BalanceQueryPort
    private lateinit var eventPublisher: AccountEventPublisher
    private lateinit var ibanGenerator: IbanGenerator
    private lateinit var pocketRepository: CurrencyPocketRepository
    private lateinit var sanctionsScreening: AccountSanctionsScreeningPort
    private lateinit var productCatalog: ProductCatalogPort
    private val pinOutcomes = mutableListOf<PinOutcome>()
    private lateinit var metrics: DomainMetrics
    private lateinit var notificationRequestPort: NotificationRequestPort
    private lateinit var service: AccountService
    private lateinit var passport: PassportCommitment

    @BeforeEach
    fun setUp() {
        accountRepository = mockk()
        balancePort = mockk()
        eventPublisher = mockk()
        ibanGenerator = mockk()
        pocketRepository = mockk()
        sanctionsScreening = mockk()
        productCatalog = mockk()
        metrics = mockk(relaxed = true)
        notificationRequestPort = mockk(relaxed = true)
        // Default: an ACTIVE CZK product with a PUBLISHED revision, so every test that does not care
        // about the pin opens normally. The pin tests below override these (ADR-0341 D1).
        coEvery { productCatalog.findById(any()) } answers {
            ProductLookupResult.Found(CatalogProduct(firstArg(), "CURRENT_STANDARD", "ACTIVE", "CZK"))
        }
        coEvery { productCatalog.resolvePublishedRevision(any(), any()) } returns
            RevisionResolution.Published(PUBLISHED_REVISION)
        pinOutcomes.clear()
        service =
            AccountService(
                accountRepository,
                balancePort,
                eventPublisher,
                ibanGenerator,
                pocketRepository,
                sanctionsScreening,
                ProductRevisionPinning(productCatalog, ProductRevisionPinMetrics { pinOutcomes += it }),
                metrics,
                Clock.fixed(Instant.parse("2024-01-15T12:00:00Z"), ZoneOffset.UTC),
                notificationRequestPort,
                mockk<PassportCommitment>().also { p ->
                    passport = p
                    coEvery { p.find(any()) } returns null
                    coEvery { p.openingFor(any()) } returns null
                },
                mockk(),
            ).also { it.irOpening = ProductIrOpeningDecision.LegacyDecides }
    }

    @Test
    fun `open account writes the created event through the outbox and does not call balance-service`(): Unit =
        runBlocking {
            val iban = Iban.of("CZ6508000000192000145399")
            val command = openAccountCommand()
            val eventFactory = slot<(Account) -> DomainEvent>()

            coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
            every { ibanGenerator.generate(command.currency) } returns iban
            coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
            coEvery { accountRepository.existsByIban(iban) } returns false
            coEvery {
                accountRepository.saveNewAccount(any(), any(), any(), any(), capture(eventFactory))
            } answers { firstArg() }

            val result = service.openAccount(command)

            assertThat(result.accountNumber).isEqualTo(iban)
            assertThat(result.status).isEqualTo(AccountStatus.ACTIVE)

            coVerify {
                accountRepository.saveNewAccount(
                    match {
                        it.partyId == command.partyId &&
                            it.productId == command.productId &&
                            it.currency == command.currency &&
                            it.status == AccountStatus.ACTIVE
                    },
                    match { it.isPrimary && it.currency == command.currency },
                    eq(command.idempotencyKey),
                    isNull(),
                    any(),
                )
            }
            // The event is built from the persisted row and written to the outbox in the opening
            // transaction; nothing is sent directly to Kafka after the commit any more.
            val event = eventFactory.captured(result) as AccountCreatedEvent
            assertThat(event.aggregateId).isEqualTo(result.id)
            assertThat(event.accountNumber).isEqualTo(iban.value)
            assertThat(event.accountType).isEqualTo(command.accountType)
            assertThat(event.partyId).isEqualTo(command.partyId)
            assertThat(event.currency).isEqualTo(command.currency.code)
            // AuditConsumer attribution (#3994/#5256): passed explicitly at the construction site.
            assertThat(event.sourceService).isEqualTo("account-service")
            coVerify(exactly = 0) { eventPublisher.publish(any(), any(), any()) }

            // Balance init is event-driven (ADR-0267, #550): openAccount no longer makes a
            // synchronous balancePort.initialize REST call — balance-service's BalanceInitConsumer
            // seeds the zero balance from the AccountCreated event above. Encode that contract.
            coVerify(exactly = 0) { balancePort.initialize(any(), any(), any()) }
        }

    private fun irDecides(outcome: IrOpeningOutcome) {
        service.irOpening = ProductIrOpeningDecision { outcome }
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        every { ibanGenerator.generate(any()) } returns Iban.of("CZ6508000000192000145399")
        coEvery { accountRepository.existsByIban(any()) } returns false
        coEvery { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) } answers { firstArg() }
    }

    @Test
    fun `decision-mode ir - an IR reject refuses the opening and writes nothing`() {
        irDecides(IrOpeningOutcome.Rejected("open.kyc", "KYC_INCOMPLETE"))
        assertThatThrownBy { runBlocking { service.openAccount(openAccountCommand()) } }
            .isInstanceOf(ProductIrOpeningRejectedException::class.java)
        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `decision-mode ir - an undecidable opening is refused and writes nothing`() {
        irDecides(IrOpeningOutcome.Refused(IrOpeningRefusal.VERIFIER_UNAVAILABLE))
        assertThatThrownBy { runBlocking { service.openAccount(openAccountCommand()) } }
            .isInstanceOf(ProductIrOpeningRefusedException::class.java)
            .extracting { (it as ProductIrOpeningRefusedException).reason }
            .isEqualTo(IrOpeningRefusal.VERIFIER_UNAVAILABLE)
        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `decision-mode ir - a passport opening is decided before the passport intent is written`() {
        irDecides(IrOpeningOutcome.Rejected("open.kyc", null))
        // prepare succeeds if reached, so only the ordering (not a missing stub) can make this test fail.
        coEvery { passport.prepare(any()) } answers { firstArg() }
        val command = openAccountCommand().copy(passportGrantId = UUID.randomUUID(), requestHash = "h".repeat(64))
        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(ProductIrOpeningRejectedException::class.java)
        coVerify(exactly = 0) { passport.prepare(any()) }
        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `decision-mode ir - a pinless opening is refused as undecidable, never decided on legacy`() {
        // The null-pin branch of decideWithIr, reached directly: the wire code is PRODUCT_IR_UNDECIDABLE,
        // the NO_IR reason is only logged and counted.
        service.irOpening = ProductIrOpeningDecision { error("a pinless opening must not reach the IR") }
        val thrown = runCatching { runBlocking { service.decideWithIr(null, "CZK", null) } }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(ProductIrOpeningRefusedException::class.java)
        val e = thrown as ProductIrOpeningRefusedException
        assertThat(e.reason).isEqualTo(IrOpeningRefusal.NO_IR)
        assertThat(e.errorCode).isEqualTo(ProductIrOpeningErrorCode.PRODUCT_IR_UNDECIDABLE)
        assertThat(e.retryAfter).isNull()
    }

    @Test
    fun `decision-mode ir - an allowed opening is saved`(): Unit = runBlocking {
        irDecides(IrOpeningOutcome.Allowed("CURRENT_STANDARD", listOf("open.welcome")))
        service.openAccount(openAccountCommand())
        coVerify(exactly = 1) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `open account fails fast on iban collision`() {
        val iban = Iban.of("CZ6508000000192000145399")
        val command = openAccountCommand()

        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        every { ibanGenerator.generate(command.currency) } returns iban
        coEvery { accountRepository.existsByIban(iban) } returns true

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("IBAN collision")

        coVerify(exactly = 0) {
            accountRepository.saveNewAccount(any(), any(), any(), any(), any())
            balancePort.initialize(any(), any(), any())
            eventPublisher.publish(any(), any(), any())
        }
    }

    @Test
    fun `list accounts decodes incoming cursor and emits next cursor from last returned item`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val afterId = UUID.randomUUID()
        val accounts = listOf(
            account(id = UUID.randomUUID(), partyId = partyId),
            account(id = UUID.randomUUID(), partyId = partyId),
            account(id = UUID.randomUUID(), partyId = partyId),
        )

        coEvery { accountRepository.findByPartyId(partyId, 3, afterId) } returns accounts

        val page = service.listAccounts(
            ListAccountsQuery(
                partyId = partyId,
                limit = 2,
                afterCursor = CursorEncoder.encode(afterId.toString()),
            ),
        )

        assertThat(page.data).containsExactly(accounts[0], accounts[1])
        assertThat(page.pagination.hasNextPage).isTrue()
        assertThat(CursorEncoder.decode(page.pagination.nextCursor!!)).isEqualTo(accounts[1].id.toString())
    }

    @Test
    fun `list accounts caps the requested page size at fifty`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), null) } returns emptyList()

        val page = service.listAccounts(ListAccountsQuery(partyId = partyId, limit = 100))

        assertThat(page.pagination.limit).isEqualTo(AccountService.MAX_SEARCH_LIMIT)
        coVerify { accountRepository.findByPartyId(partyId, AccountService.MAX_SEARCH_LIMIT + 1, null) }
    }

    @Test
    fun `search normalizes the fragment (strips spaces, upper-cases) before querying`(): Unit = runBlocking {
        val captured = slot<String>()
        coEvery { accountRepository.searchByIban(capture(captured), any(), null) } returns emptyList()

        service.searchAccounts(SearchAccountsQuery(query = "cz65 0800", limit = 20))

        assertThat(captured.captured).isEqualTo("CZ650800")
    }

    @Test
    fun `search below the minimum fragment length returns empty without touching the repository`(): Unit = runBlocking {
        val page = service.searchAccounts(SearchAccountsQuery(query = " c ", limit = 20))

        assertThat(page.data).isEmpty()
        assertThat(page.pagination.hasNextPage).isFalse()
        coVerify(exactly = 0) { accountRepository.searchByIban(any(), any(), any()) }
    }

    @Test
    fun `search decodes incoming cursor, caps the page and emits next cursor from last item`(): Unit = runBlocking {
        val afterId = UUID.randomUUID()
        val accounts = listOf(
            account(id = UUID.randomUUID(), partyId = UUID.randomUUID()),
            account(id = UUID.randomUUID(), partyId = UUID.randomUUID()),
            account(id = UUID.randomUUID(), partyId = UUID.randomUUID()),
        )
        coEvery { accountRepository.searchByIban("0800", 3, afterId) } returns accounts

        val page = service.searchAccounts(
            SearchAccountsQuery(query = "0800", limit = 2, afterCursor = CursorEncoder.encode(afterId.toString())),
        )

        assertThat(page.data).containsExactly(accounts[0], accounts[1])
        assertThat(page.pagination.hasNextPage).isTrue()
        assertThat(CursorEncoder.decode(page.pagination.nextCursor!!)).isEqualTo(accounts[1].id.toString())
    }

    @Test
    fun `list active accounts decodes incoming cursor and emits next cursor from last item`(): Unit = runBlocking {
        val afterId = UUID.randomUUID()
        val accounts = listOf(
            account(id = UUID.randomUUID(), partyId = UUID.randomUUID()),
            account(id = UUID.randomUUID(), partyId = UUID.randomUUID()),
            account(id = UUID.randomUUID(), partyId = UUID.randomUUID()),
        )
        coEvery { accountRepository.findActive(3, afterId) } returns accounts

        val page = service.listActiveAccounts(
            ListActiveAccountsQuery(limit = 2, afterCursor = CursorEncoder.encode(afterId.toString())),
        )

        assertThat(page.data).containsExactly(accounts[0], accounts[1])
        assertThat(page.pagination.hasNextPage).isTrue()
        assertThat(CursorEncoder.decode(page.pagination.nextCursor!!)).isEqualTo(accounts[1].id.toString())
    }

    @Test
    fun `list active accounts caps the page size at the sweep maximum`(): Unit = runBlocking {
        coEvery { accountRepository.findActive(any(), null) } returns emptyList()

        service.listActiveAccounts(ListActiveAccountsQuery(limit = 9999))

        coVerify { accountRepository.findActive(AccountService.MAX_ACTIVE_LIST_LIMIT + 1, null) }
    }

    // ── Sanctions gate tests (ADR-0032 §C) ────────────────────────────────────

    @Test
    fun `openAccount is blocked when sanctions screening returns HIT`() {
        val command = openAccountCommand(legalName = "Sanctioned Person")

        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns
            SanctionsScreenResult("HIT", 0.98, "Sanctioned Person")

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(AccountOpeningBlockedByScreeningException::class.java)

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
        // #4348 hazard: a blocked open must never share the accountCreated count with a real one.
        verify(exactly = 0) { metrics.accountCreated(any(), any()) }
    }

    @Test
    fun `openAccount is blocked when sanctions screening returns REVIEW`() {
        val command = openAccountCommand(legalName = "Fuzzy Match Person")

        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns
            SanctionsScreenResult("REVIEW", 0.72, "Fuzzy Match Person")

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(AccountOpeningBlockedByScreeningException::class.java)

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { metrics.accountCreated(any(), any()) }
    }

    /**
     * sanctions-service's real vocabulary. The gate used to block only HIT and REVIEW — a status
     * sanctions never returns — so every one of these opened the account.
     */
    @ParameterizedTest
    @ValueSource(strings = ["HIT", "POTENTIAL_HIT", "ESCALATED", "UNKNOWN", "SOMETHING_NEW"])
    fun `openAccount is blocked for every screening status other than CLEAR and WHITELISTED`(status: String) {
        val command = openAccountCommand(legalName = "Fuzzy Match Person")

        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns
            SanctionsScreenResult(status, 0.72, "Fuzzy Match Person")

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .describedAs("status %s must not open an account", status)
            .isInstanceOf(AccountOpeningBlockedByScreeningException::class.java)

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { metrics.accountCreated(any(), any()) }
    }

    @Test
    fun `openAccount proceeds when compliance has WHITELISTED the match`(): Unit = runBlocking {
        val iban = Iban.of("CZ6508000000192000145399")
        val command = openAccountCommand(legalName = "Cleared Customer")

        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen("Cleared Customer", any(), any()) } returns
            SanctionsScreenResult("WHITELISTED", 0.9, "Cleared Customer")
        every { ibanGenerator.generate(command.currency) } returns iban
        coEvery { accountRepository.existsByIban(iban) } returns false
        coEvery { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) } answers { firstArg() }
        coEvery { balancePort.initialize(any(), any(), any()) } returns Unit
        coEvery { eventPublisher.publish(any(), any(), any()) } returns Unit

        assertThat(service.openAccount(command).status).isEqualTo(AccountStatus.ACTIVE)
    }

    @Test
    fun `openAccount fails closed when sanctions service is unavailable`() {
        val command = openAccountCommand(legalName = "Test Customer")

        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } throws
            AccountScreeningUnavailableException(RuntimeException("timeout"))

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(AccountScreeningUnavailableException::class.java)

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { metrics.accountCreated(any(), any()) }
    }

    @Test
    fun `openAccount proceeds when sanctions screening returns CLEAR`(): Unit = runBlocking {
        val iban = Iban.of("CZ6508000000192000145399")
        val command = openAccountCommand(legalName = "Clean Customer")

        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen("Clean Customer", any(), any()) } returns
            SanctionsScreenResult("CLEAR", 0.0, null)
        every { ibanGenerator.generate(command.currency) } returns iban
        coEvery { accountRepository.existsByIban(iban) } returns false
        coEvery { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) } answers { firstArg() }
        coEvery { balancePort.initialize(any(), any(), any()) } returns Unit
        coEvery { eventPublisher.publish(any(), any(), any()) } returns Unit

        val result = service.openAccount(command)

        assertThat(result.status).isEqualTo(AccountStatus.ACTIVE)
        coVerify(exactly = 1) { sanctionsScreening.screen("Clean Customer", any(), any()) }
    }

    @Test
    fun `openAccount passes party identity separately from the per-attempt screening key`(): Unit = runBlocking {
        val iban = Iban.of("CZ6508000000192000145399")
        val command = openAccountCommand(legalName = "Clean Customer")
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        every { ibanGenerator.generate(command.currency) } returns iban
        coEvery { accountRepository.existsByIban(iban) } returns false
        coEvery { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) } answers { firstArg() }
        coEvery { balancePort.initialize(any(), any(), any()) } returns Unit
        coEvery { eventPublisher.publish(any(), any(), any()) } returns Unit

        service.openAccount(command)

        coVerify(exactly = 1) {
            sanctionsScreening.screen(
                command.legalName,
                "account-open:${command.partyId}:${command.idempotencyKey}",
                command.partyId.toString(),
            )
        }
    }

    @Test
    fun `openAccount persists sanctions result on saved account (ADR-0032 §C)`(): Unit = runBlocking {
        val iban = Iban.of("CZ6508000000192000145399")
        val command = openAccountCommand(legalName = "Alice Example")
        val savedSlot = slot<Account>()

        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen("Alice Example", any(), any()) } returns
            SanctionsScreenResult("CLEAR", 0.05, null)
        every { ibanGenerator.generate(command.currency) } returns iban
        coEvery { accountRepository.existsByIban(iban) } returns false
        coEvery { accountRepository.saveNewAccount(capture(savedSlot), any(), any(), any(), any()) } answers
            { firstArg() }
        coEvery { balancePort.initialize(any(), any(), any()) } returns Unit
        coEvery { eventPublisher.publish(any(), any(), any()) } returns Unit

        service.openAccount(command)

        assertThat(savedSlot.captured.sanctionsStatus).isEqualTo("CLEAR")
        assertThat(savedSlot.captured.sanctionsScreenedAt).isNotNull()
    }

    // --- Product validation at account-open (issue #668) --------------------------------------

    @Test
    fun `openAccount refuses a product that product-catalog confirms does not exist`() {
        val command = openAccountCommand()
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        coEvery { productCatalog.findById(command.productId) } returns ProductLookupResult.NotFound

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(ProductNotEligibleException::class.java)
            .hasMessageContaining("does not exist")

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `openAccount refuses a product that is not ACTIVE`() {
        val command = openAccountCommand()
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        coEvery { productCatalog.findById(command.productId) } returns
            ProductLookupResult.Found(CatalogProduct(command.productId, "SAVINGS_STANDARD", "DRAFT", "CZK"))

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(ProductNotEligibleException::class.java)
            .hasMessageContaining("DRAFT")

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `openAccount proceeds when product-catalog confirms an ACTIVE product`(): Unit = runBlocking {
        val iban = Iban.of("CZ6508000000192000145399")
        val command = openAccountCommand()
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        coEvery { productCatalog.findById(command.productId) } returns
            ProductLookupResult.Found(CatalogProduct(command.productId, "SAVINGS_STANDARD", "ACTIVE", "CZK"))
        every { ibanGenerator.generate(command.currency) } returns iban
        coEvery { accountRepository.existsByIban(iban) } returns false
        coEvery { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) } answers { firstArg() }
        coEvery { eventPublisher.publish(any(), any(), any()) } returns Unit

        val result = service.openAccount(command)

        assertThat(result.status).isEqualTo(AccountStatus.ACTIVE)
    }

    @Test
    fun `openAccount refuses a confirmed product currency mismatch`() {
        val command = openAccountCommand()
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        coEvery { productCatalog.findById(command.productId) } returns
            ProductLookupResult.Found(CatalogProduct(command.productId, "SAVINGS_STANDARD", "ACTIVE", "EUR"))

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(ProductNotEligibleException::class.java)
            .hasMessageContaining("EUR, not CZK")

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
    }

    // --- Product-revision pin at opening (ADR-0341 D1, ADR-0352 phase 3) -------------------------

    @Test
    fun `openAccount is refused and persists nothing when product-catalog is unreachable`() {
        val command = openAccountCommand()
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        coEvery { productCatalog.findById(command.productId) } returns ProductLookupResult.Unavailable

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(ProductCatalogUnavailableException::class.java)

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { eventPublisher.publish(any(), any(), any()) }
        assertThat(pinOutcomes).containsExactly(PinOutcome.CATALOG_UNAVAILABLE)
    }

    @Test
    fun `openAccount is refused when the revision lookup is unreachable even though the product resolved`() {
        val command = openAccountCommand()
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        coEvery { productCatalog.resolvePublishedRevision(command.productId, any()) } returns
            RevisionResolution.Unavailable

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(ProductCatalogUnavailableException::class.java)

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
        assertThat(pinOutcomes).containsExactly(PinOutcome.CATALOG_UNAVAILABLE)
    }

    @Test
    fun `openAccount is refused when the offering has no PUBLISHED revision`() {
        val command = openAccountCommand()
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        coEvery { productCatalog.resolvePublishedRevision(command.productId, any()) } returns
            RevisionResolution.NoPublishedRevision

        assertThatThrownBy { runBlocking { service.openAccount(command) } }
            .isInstanceOf(ProductRevisionNotPublishedException::class.java)
            .hasMessageContaining(command.productId.toString())

        coVerify(exactly = 0) { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) }
        assertThat(pinOutcomes).containsExactly(PinOutcome.NO_PUBLISHED_REVISION)
    }

    @Test
    fun `a successful opening pins the published revision at openedAt and emits it in the event`(): Unit = runBlocking {
        val iban = Iban.of("CZ6508000000192000145399")
        val command = openAccountCommand()
        val eventFactory = slot<(Account) -> DomainEvent>()
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        every { ibanGenerator.generate(command.currency) } returns iban
        coEvery { accountRepository.existsByIban(iban) } returns false
        coEvery {
            accountRepository.saveNewAccount(any(), any(), any(), any(), capture(eventFactory))
        } answers { firstArg() }

        val result = service.openAccount(command)

        val pin = checkNotNull(result.productRevisionPin)
        assertThat(pin.revisionId).isEqualTo(PUBLISHED_REVISION.revisionId)
        assertThat(pin.revisionNumber).isEqualTo(PUBLISHED_REVISION.number)
        assertThat(pin.offeringId).isEqualTo(PUBLISHED_REVISION.offeringId)
        assertThat(pin.contentHash).isEqualTo(PUBLISHED_REVISION.contentHash)
        assertThat(pin.irRevisionHash).isEqualTo(PUBLISHED_REVISION.irRevisionHash)
        assertThat(pin.irVersion).isEqualTo(PUBLISHED_REVISION.irVersion)
        assertThat(pin.productCode).isEqualTo("CURRENT_STANDARD")
        // Taken from the injected clock, at the same instant as openedAt — never a wall-clock read.
        assertThat(pin.pinnedAt).isEqualTo(Instant.parse("2024-01-15T12:00:00Z")).isEqualTo(result.openedAt)
        // The revision is resolved AS OF the opening instant, not "whatever is published later".
        coVerify {
            productCatalog.resolvePublishedRevision(command.productId, Instant.parse("2024-01-15T12:00:00Z"))
        }

        val event = eventFactory.captured(result) as AccountCreatedEvent
        val wire = checkNotNull(event.productRevision)
        assertThat(wire.revisionId).isEqualTo(pin.revisionId)
        assertThat(wire.revisionNumber).isEqualTo(pin.revisionNumber)
        assertThat(wire.irRevisionHash).isEqualTo(pin.irRevisionHash)
        assertThat(wire.pinnedAt).isEqualTo(pin.pinnedAt)
        assertThat(pinOutcomes).containsExactly(PinOutcome.PINNED)
    }

    @Test
    fun `open account counts accountCreated with product type and currency`(): Unit = runBlocking {
        val iban = Iban.of("CZ6508000000192000145399")
        val command = openAccountCommand()
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        every { ibanGenerator.generate(command.currency) } returns iban
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { accountRepository.existsByIban(iban) } returns false
        coEvery { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) } answers { firstArg() }
        coEvery { eventPublisher.publish(any(), any(), any()) } returns Unit

        service.openAccount(command)

        verify(exactly = 1) { metrics.accountCreated("CURRENT", "CZK") }
    }

    @Test
    fun `checker refuses a concurrent account update before writes and notifications`(): Unit = runBlocking {
        val current = account(UUID.randomUUID(), UUID.randomUUID()).copy(version = 3L)
        val actor = UUID.randomUUID()
        coEvery { accountRepository.findById(current.id) } returns current

        assertThatThrownBy {
            runBlocking { service.closeAccount(CloseAccountCommand(current.id, "case", actor, 2L)) }
        }.isInstanceOf(AccountUpdateConflictException::class.java)
        assertThatThrownBy {
            runBlocking { service.freezeAccount(FreezeAccountCommand(current.id, "case", actor, 2L)) }
        }.isInstanceOf(AccountUpdateConflictException::class.java)
        coEvery { accountRepository.findById(current.id) } returns current.freeze()
        assertThatThrownBy {
            runBlocking { service.unfreezeAccount(UnfreezeAccountCommand(current.id, "case", actor, 2L)) }
        }.isInstanceOf(AccountUpdateConflictException::class.java)

        coVerify(exactly = 0) { accountRepository.update(any()) }
        coVerify(exactly = 0) { eventPublisher.publish(any(), any(), any()) }
    }

    @Test
    fun `close account counts accountClosed with product type and a normalized reason`(): Unit = runBlocking {
        val acc = account(UUID.randomUUID(), UUID.randomUUID())
        coEvery { accountRepository.findById(acc.id) } returns acc
        coEvery { accountRepository.update(any()) } answers { firstArg() }
        coEvery { eventPublisher.publish(any(), any(), any()) } returns Unit
        coEvery { balancePort.getByAccount(acc.id) } returns emptyList()

        service.closeAccount(
            CloseAccountCommand(
                accountId = acc.id,
                reason = "Customer requested closure",
                requestedBy = UUID.randomUUID(),
            ),
        )

        verify(exactly = 1) { metrics.accountClosed("CURRENT", "customer_request") }
    }

    @Test
    fun `close reason is normalized to a bounded low-cardinality set`() {
        assertThat(AccountService.closeReasonTag(null)).isEqualTo("unspecified")
        assertThat(AccountService.closeReasonTag("   ")).isEqualTo("unspecified")
        assertThat(AccountService.closeReasonTag("Suspected FRAUD ring")).isEqualTo("fraud")
        assertThat(AccountService.closeReasonTag("Regulatory / court order")).isEqualTo("regulatory")
        assertThat(AccountService.closeReasonTag("Customer requested")).isEqualTo("customer_request")
        assertThat(AccountService.closeReasonTag("acct-7af3-free-text-9931")).isEqualTo("other")
    }

    // ── Savings goal (ADR-0153) ────────────────────────────────────────────────

    @Test
    fun `updateSavingsGoal persists the goal fields on the account`(): Unit = runBlocking {
        val acc = account(UUID.randomUUID(), UUID.randomUUID())
        coEvery { accountRepository.findById(acc.id) } returns acc
        val captured = slot<Account>()
        coEvery { accountRepository.update(capture(captured)) } answers { firstArg() }

        val result = service.updateSavingsGoal(
            com.openbank.account.application.port.`in`.UpdateSavingsGoalCommand(
                accountId = acc.id,
                name = "Nová lednička",
                targetMinorUnits = 4_000_000L,
                targetDate = java.time.LocalDate.of(2026, 12, 1),
                requestedBy = UUID.randomUUID(),
            ),
        )

        assertThat(captured.captured.goalName).isEqualTo("Nová lednička")
        assertThat(captured.captured.goalTargetMinorUnits).isEqualTo(4_000_000L)
        assertThat(captured.captured.goalTargetDate).isEqualTo(java.time.LocalDate.of(2026, 12, 1))
        assertThat(result.goalName).isEqualTo("Nová lednička")
    }

    @Test
    fun `updateSavingsGoal rejects a non-positive target`(): Unit = runBlocking {
        val acc = account(UUID.randomUUID(), UUID.randomUUID())
        coEvery { accountRepository.findById(acc.id) } returns acc

        assertThatThrownBy {
            runBlocking {
                service.updateSavingsGoal(
                    com.openbank.account.application.port.`in`.UpdateSavingsGoalCommand(
                        accountId = acc.id,
                        name = "Cíl",
                        targetMinorUnits = 0L,
                        targetDate = null,
                        requestedBy = UUID.randomUUID(),
                    ),
                )
            }
        }.isInstanceOf(IllegalArgumentException::class.java)

        coVerify(exactly = 0) { accountRepository.update(any()) }
    }

    @Test
    fun `updateSavingsGoal rejects a blank name`(): Unit = runBlocking {
        val acc = account(UUID.randomUUID(), UUID.randomUUID())
        coEvery { accountRepository.findById(acc.id) } returns acc

        assertThatThrownBy {
            runBlocking {
                service.updateSavingsGoal(
                    com.openbank.account.application.port.`in`.UpdateSavingsGoalCommand(
                        accountId = acc.id,
                        name = "   ",
                        targetMinorUnits = 1_000L,
                        targetDate = null,
                        requestedBy = UUID.randomUUID(),
                    ),
                )
            }
        }.isInstanceOf(IllegalArgumentException::class.java)

        coVerify(exactly = 0) { accountRepository.update(any()) }
    }

    @Test
    fun `clearSavingsGoal nulls all three goal fields`(): Unit = runBlocking {
        val acc = account(UUID.randomUUID(), UUID.randomUUID()).copy(
            goalName = "Dovolená",
            goalTargetMinorUnits = 5_000_000L,
            goalTargetDate = java.time.LocalDate.of(2026, 9, 1),
        )
        coEvery { accountRepository.findById(acc.id) } returns acc
        val captured = slot<Account>()
        coEvery { accountRepository.update(capture(captured)) } answers { firstArg() }

        val result = service.clearSavingsGoal(
            com.openbank.account.application.port.`in`.ClearSavingsGoalCommand(
                accountId = acc.id,
                requestedBy = UUID.randomUUID(),
            ),
        )

        assertThat(captured.captured.goalName).isNull()
        assertThat(captured.captured.goalTargetMinorUnits).isNull()
        assertThat(captured.captured.goalTargetDate).isNull()
        assertThat(result.goalTargetMinorUnits).isNull()
    }

    @Test
    fun `openAccount refuses a TERM_DEPOSIT without a terms version`() {
        // #9044: a term deposit must never open without a record of the terms it was opened
        // under — they carry the early-withdrawal penalty and the notice period. The refusal is
        // an IllegalArgumentException (400 at the REST layer), before any screening or persist.
        val command = openAccountCommand().copy(accountType = AccountType.TERM_DEPOSIT)
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)

        assertThatThrownBy {
            runBlocking { service.openAccount(command) }
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("termsVersion is required")
    }

    @Test
    fun `openAccount persists the terms record on a TERM_DEPOSIT`(): Unit = runBlocking {
        val iban = Iban.of("CZ6508000000192000145399")
        val command = openAccountCommand().copy(
            accountType = AccountType.TERM_DEPOSIT,
            termsVersion = "2026-01",
            termsUrl = "https://docs.example/td-2026-01.pdf",
            termsEffectiveFrom = java.time.LocalDate.parse("2026-01-01"),
        )
        coEvery { sanctionsScreening.screen(any(), any(), any()) } returns SanctionsScreenResult("CLEAR", 0.0, null)
        every { ibanGenerator.generate(command.currency) } returns iban
        coEvery { accountRepository.findByIdempotencyKey(any()) } returns null
        coEvery { accountRepository.existsByIban(iban) } returns false
        coEvery { accountRepository.saveNewAccount(any(), any(), any(), any(), any()) } answers { firstArg() }
        coEvery { eventPublisher.publish(any(), any(), any()) } returns Unit

        val result = service.openAccount(command)

        assertThat(result.termsVersion).isEqualTo("2026-01")
        coVerify {
            accountRepository.saveNewAccount(
                match {
                    it.termsVersion == "2026-01" &&
                        it.termsUrl == "https://docs.example/td-2026-01.pdf" &&
                        it.termsEffectiveFrom == java.time.LocalDate.parse("2026-01-01")
                },
                any(),
                any(),
                any(),
                any(),
            )
        }
    }

    private companion object {
        val PUBLISHED_REVISION = PublishedRevision(
            revisionId = UUID.fromString("00000000-0000-0000-0000-00000000a001"),
            offeringId = UUID.fromString("00000000-0000-0000-0000-00000000b001"),
            number = 3,
            contentHash = "a".repeat(64),
            irRevisionHash = "b".repeat(64),
            irVersion = 1,
        )
    }

    private fun openAccountCommand(legalName: String = "Test Customer") = OpenAccountCommand(
        idempotencyKey = "idem-123",
        partyId = UUID.randomUUID(),
        productId = UUID.randomUUID(),
        accountType = AccountType.CURRENT,
        currency = CurrencyCode.CZK,
        requestedBy = UUID.randomUUID(),
        legalName = legalName,
    )

    private fun account(id: UUID, partyId: UUID) = Account(
        id = id,
        accountNumber = Iban.of("CZ6508000000192000145399"),
        accountType = AccountType.CURRENT,
        partyId = partyId,
        productId = UUID.randomUUID(),
        currency = CurrencyCode.CZK,
        status = AccountStatus.ACTIVE,
        openedAt = Instant.now(),
        closedAt = null,
        version = 0L,
    )
}
