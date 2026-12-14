// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.kafka

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.`in`.AccountUseCase
import com.openbank.account.application.port.`in`.OpenAccountCommand
import com.openbank.account.application.port.out.AccountRepository
import com.openbank.account.application.port.out.NotificationRequestPort
import com.openbank.account.application.port.out.PartyMandateProjectionRepository
import com.openbank.account.application.port.out.WelcomeBonusPort
import com.openbank.account.application.usecase.PartyStandingService
import com.openbank.account.domain.model.Account
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.AccountType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.util.Optional
import java.util.UUID

private class TransientDownstreamFailure : RuntimeException("transaction-service down")

private val RETAIL_PRODUCT = UUID.fromString("00000000-0000-0000-0000-0000000000c2")
private val BUSINESS_PRODUCT = UUID.fromString("d4275d2a-1343-3052-a6c0-8a99149b6c62")

class PartyEventConsumerTest {

    private val accountUseCase: AccountUseCase = mockk(relaxed = true)
    private val accountRepository: AccountRepository = mockk()
    private val welcomeBonusPort: WelcomeBonusPort = mockk(relaxed = true)
    private val notificationRequestPort: NotificationRequestPort = mockk(relaxed = true)
    private val partyMandateRepository: PartyMandateProjectionRepository = mockk(relaxed = true)
    private val objectMapper = ObjectMapper()
    private val partyStanding: PartyStandingService = mockk(relaxed = true)

    private fun consumer(bonusEnabled: Boolean, openBusiness: Boolean = false, bonusExcludedPartyId: UUID? = null) =
        PartyEventConsumer(
            accountUseCase = accountUseCase,
            accountRepository = accountRepository,
            objectMapper = objectMapper,
            defaultProductId = "00000000-0000-0000-0000-0000000000c2",
            savingsProductId = "00000000-0000-0000-0000-0000000000c3",
            defaultCurrency = "CZK",
            systemActorId = "00000000-0000-0000-0000-0000000005ec",
            welcomeBonusPort = welcomeBonusPort,
            welcomeBonusEnabled = bonusEnabled,
            welcomeBonusExcludedPartyId = Optional.ofNullable(bonusExcludedPartyId),
            welcomeBonusAmount = BigDecimal("100000.00"),
            welcomeBonusCurrency = "CZK",
            notificationRequestPort = notificationRequestPort,
            partyMandateRepository = partyMandateRepository,
            openBusinessAccounts = openBusiness,
            businessProductId = BUSINESS_PRODUCT.toString(),
            businessCurrency = "EUR",
            partyStanding = partyStanding,
        )

    private fun pendingAccount(
        id: UUID,
        type: AccountType = AccountType.CURRENT,
        product: UUID = RETAIL_PRODUCT,
    ): Account = mockk {
        every { this@mockk.id } returns id
        every { status } returns AccountStatus.PENDING_ACTIVATION
        every { accountType } returns type
        every { productId } returns product
    }

    // Wire contract = the DEPLOYED producer (party-service KafkaPartyEventPublisher): a FLAT
    // envelope on topic openbank.party.events. These fixtures MUST mirror that producer's
    // serialized output byte-for-byte, otherwise a green unit test hides a runtime no-op.
    private fun createdEvent(partyId: UUID, legalName: String = "Jan Novák", partyType: String = "INDIVIDUAL") =
        """{"eventType":"PARTY_CREATED","partyId":"$partyId","partyType":"$partyType",""" +
            """"status":"PENDING_KYC","legalName":"$legalName","email":"jan@example.cz","occurredAt":"2026-06-11T08:00:00Z"}"""

    private fun activeEvent(partyId: UUID) =
        """{"eventType":"PARTY_UPDATED","partyId":"$partyId","partyType":"INDIVIDUAL",""" +
            """"status":"ACTIVE","legalName":"Jan Novák","email":"jan@example.cz","occurredAt":"2026-06-11T08:05:00Z"}"""

    private fun mandateEvent(
        type: String,
        principal: UUID,
        mandate: UUID,
        agent: UUID,
        authority: String,
        quorum: Int,
    ) = """{"eventType":"$type","partyId":"$principal",""" +
        """"mandateId":"$mandate","agentPartyId":"$agent","authority":"$authority",""" +
        """"requiredSignatures":$quorum,"status":"ACTIVE"}"""

    @Test
    fun `mandate grant projects exact authority and quorum`(): Unit = runBlocking {
        val principal = UUID.randomUUID()
        val mandate = UUID.randomUUID()
        val agent = UUID.randomUUID()

        consumer(false).consume(mandateEvent("PARTY_MANDATE_GRANTED", principal, mandate, agent, "JOINT", 2))

        coVerify {
            partyMandateRepository.upsert(
                match {
                    it.id == mandate &&
                        it.principalPartyId == principal &&
                        it.agentPartyId == agent &&
                        it.authority == "JOINT" &&
                        it.requiredSignatures == 2 &&
                        it.active
                },
            )
        }
    }

    @Test
    fun `mandate revoke disables the projected authority`(): Unit = runBlocking {
        val principal = UUID.randomUUID()
        val mandate = UUID.randomUUID()

        consumer(false).consume(
            """{"eventType":"PARTY_MANDATE_REVOKED","partyId":"$principal","mandateId":"$mandate"}""",
        )

        coVerify { partyMandateRepository.revoke(mandate) }
    }

    @Test
    fun `PARTY_CREATED for an individual opens PENDING_ACTIVATION current and savings accounts`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns emptyList()
        val cmds = mutableListOf<OpenAccountCommand>()
        coEvery { accountUseCase.openAccount(capture(cmds)) } returns mockk(relaxed = true)

        consumer(bonusEnabled = false).consume(createdEvent(partyId, legalName = "Jan Novák"))

        coVerify(exactly = 2) { accountUseCase.openAccount(any()) }
        val current = cmds.single { it.accountType == AccountType.CURRENT }
        assertThat(current.partyId).isEqualTo(partyId)
        assertThat(current.legalName).isEqualTo("Jan Novák") // required for sanctions screening (ADR-0032 §C)
        assertThat(current.initialStatus).isEqualTo(AccountStatus.PENDING_ACTIVATION)
        assertThat(current.idempotencyKey).isEqualTo("onboarding-account-$partyId")
        val savings = cmds.single { it.accountType == AccountType.SAVINGS }
        assertThat(savings.partyId).isEqualTo(partyId)
        assertThat(savings.legalName).isEqualTo("Jan Novák")
        assertThat(savings.initialStatus).isEqualTo(AccountStatus.PENDING_ACTIVATION)
        assertThat(savings.idempotencyKey).isEqualTo("onboarding-savings-$partyId")
        assertThat(savings.productId).isEqualTo(UUID.fromString("00000000-0000-0000-0000-0000000000c3"))
    }

    @Test
    fun `PARTY_CREATED is idempotent — existing current and savings accounts mean no re-open`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns listOf(
            pendingAccount(UUID.randomUUID(), AccountType.CURRENT),
            pendingAccount(UUID.randomUUID(), AccountType.SAVINGS),
        )

        consumer(bonusEnabled = false).consume(createdEvent(partyId))

        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
    }

    @Test
    fun `PARTY_CREATED backfills only the missing savings account for a pre-rollout party`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns listOf(
            pendingAccount(UUID.randomUUID(), AccountType.CURRENT),
        )
        val cmds = mutableListOf<OpenAccountCommand>()
        coEvery { accountUseCase.openAccount(capture(cmds)) } returns mockk(relaxed = true)

        consumer(bonusEnabled = false).consume(createdEvent(partyId))

        coVerify(exactly = 1) { accountUseCase.openAccount(any()) }
        assertThat(cmds.single().accountType).isEqualTo(AccountType.SAVINGS)
    }

    @Test
    fun `PARTY_CREATED for a company is ignored while business opening is off`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()

        consumer(bonusEnabled = false, openBusiness = false).consume(createdEvent(partyId, partyType = "COMPANY"))

        coVerify(exactly = 0) { accountRepository.findByPartyId(any(), any(), any()) }
        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
    }

    @Test
    fun `PARTY_CREATED for a company opens exactly one business CURRENT account when enabled`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns emptyList()
        val cmds = mutableListOf<OpenAccountCommand>()
        coEvery { accountUseCase.openAccount(capture(cmds)) } returns mockk(relaxed = true)

        consumer(bonusEnabled = false, openBusiness = true)
            .consume(createdEvent(partyId, legalName = "Acme s.r.o.", partyType = "COMPANY"))

        val cmd = cmds.single()
        assertThat(cmd.accountType).isEqualTo(AccountType.CURRENT)
        assertThat(cmd.productId).isEqualTo(BUSINESS_PRODUCT)
        assertThat(cmd.currency.code).isEqualTo("EUR")
        assertThat(cmd.idempotencyKey).isEqualTo("onboarding-business-account-$partyId")
        assertThat(cmd.partyId).isEqualTo(partyId)
        assertThat(cmd.legalName).isEqualTo("Acme s.r.o.")
        assertThat(cmd.initialStatus).isEqualTo(AccountStatus.PENDING_ACTIVATION)
    }

    @Test
    fun `PARTY_CREATED for a sole trader opens the business CURRENT account when enabled`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns emptyList()
        val cmds = mutableListOf<OpenAccountCommand>()
        coEvery { accountUseCase.openAccount(capture(cmds)) } returns mockk(relaxed = true)

        consumer(bonusEnabled = false, openBusiness = true).consume(createdEvent(partyId, partyType = "SOLE_TRADER"))

        assertThat(cmds.single().productId).isEqualTo(BUSINESS_PRODUCT)
    }

    @Test
    fun `redelivered company PARTY_CREATED opens nothing more`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns listOf(
            pendingAccount(UUID.randomUUID(), AccountType.CURRENT, BUSINESS_PRODUCT),
        )

        consumer(bonusEnabled = false, openBusiness = true).consume(createdEvent(partyId, partyType = "COMPANY"))

        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
    }

    @Test
    fun `PARTY_CREATED for a trust or unknown type opens nothing even when enabled`(): Unit = runBlocking {
        listOf("TRUST", "PARTNERSHIP", "").forEach { type ->
            val event = createdEvent(UUID.randomUUID(), partyType = type)
            consumer(bonusEnabled = false, openBusiness = true).consume(event)
        }

        coVerify(exactly = 0) { accountRepository.findByPartyId(any(), any(), any()) }
        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
    }

    @Test
    fun `individual onboarding is unchanged when business opening is enabled`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns emptyList()
        val cmds = mutableListOf<OpenAccountCommand>()
        coEvery { accountUseCase.openAccount(capture(cmds)) } returns mockk(relaxed = true)

        consumer(bonusEnabled = false, openBusiness = true).consume(createdEvent(partyId))

        assertThat(cmds.map { it.accountType }).containsExactlyInAnyOrder(AccountType.CURRENT, AccountType.SAVINGS)
        assertThat(cmds.single { it.accountType == AccountType.CURRENT }.productId).isEqualTo(RETAIL_PRODUCT)
    }

    private fun activation(
        partyId: UUID,
        partyType: String,
        eventType: String = "KYC_STATUS_CHANGED",
        status: String = "ACTIVE",
    ) = """{"eventType":"$eventType","partyId":"$partyId","partyType":"$partyType",""" +
        """"status":"$status","kycStatus":"APPROVED","legalName":"Acme s.r.o.","occurredAt":"2026-09-19T10:00:00Z"}"""

    @Test
    fun `an activated business party with no current account gets the business account, then activation`(): Unit =
        runBlocking {
            listOf("SOLE_TRADER", "COMPANY").forEach { type ->
                val partyId = UUID.randomUUID()
                val openedId = UUID.randomUUID()
                // First read (the open guard) sees nothing; the activation pass sees the new account.
                coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returnsMany listOf(
                    emptyList(),
                    listOf(pendingAccount(openedId, AccountType.CURRENT, BUSINESS_PRODUCT)),
                )
                val cmds = mutableListOf<OpenAccountCommand>()
                coEvery { accountUseCase.openAccount(capture(cmds)) } returns mockk(relaxed = true)

                consumer(bonusEnabled = true, openBusiness = true).consume(activation(partyId, type))

                val cmd = cmds.single()
                assertThat(cmd.idempotencyKey)
                    .describedAs("the PARTY_CREATED key, so the two paths can never open two accounts")
                    .isEqualTo("onboarding-business-account-$partyId")
                assertThat(cmd.productId).isEqualTo(BUSINESS_PRODUCT)
                assertThat(cmd.currency.code).isEqualTo("EUR")
                assertThat(cmd.accountType).isEqualTo(AccountType.CURRENT)
                assertThat(cmd.initialStatus).isEqualTo(AccountStatus.PENDING_ACTIVATION)
                coVerify(exactly = 1) { accountUseCase.activateAccount(openedId) }
            }
            coVerify(exactly = 0) { welcomeBonusPort.grantWelcomeBonus(any(), any(), any()) }
        }

    @Test
    fun `an activated business party that already has a current account opens nothing`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns listOf(
            pendingAccount(UUID.randomUUID(), AccountType.CURRENT, BUSINESS_PRODUCT),
        )

        consumer(bonusEnabled = false, openBusiness = true).consume(activation(partyId, "SOLE_TRADER"))
        consumer(bonusEnabled = false, openBusiness = true)
            .consume(activation(partyId, "SOLE_TRADER", eventType = "PARTY_UPDATED"))

        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
    }

    @Test
    fun `business activation opens nothing while business opening is off`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns emptyList()

        consumer(bonusEnabled = false, openBusiness = false).consume(activation(partyId, "COMPANY"))

        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
    }

    @Test
    fun `an activated individual with no accounts gets nothing from the activation path`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns emptyList()

        consumer(bonusEnabled = false, openBusiness = true).consume(activation(partyId, "INDIVIDUAL"))
        consumer(bonusEnabled = false, openBusiness = true).consume(activation(partyId, "TRUST"))

        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
    }

    @Test
    fun `a business party not yet ACTIVE gets no account from the status path`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns emptyList()

        consumer(bonusEnabled = false, openBusiness = true)
            .consume(activation(partyId, "COMPANY", status = "PENDING_KYC"))
        consumer(bonusEnabled = false, openBusiness = true)
            .consume(activation(partyId, "COMPANY", status = "SUSPENDED"))

        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
    }

    @Test
    fun `party ACTIVE activates the business account without a welcome bonus`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val accountId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns listOf(
            pendingAccount(accountId, AccountType.CURRENT, BUSINESS_PRODUCT),
        )

        consumer(bonusEnabled = true, openBusiness = true).consume(activeEvent(partyId))

        coVerify(exactly = 1) { accountUseCase.activateAccount(accountId) }
        coVerify(exactly = 0) { welcomeBonusPort.grantWelcomeBonus(any(), any(), any()) }
    }

    @Test
    fun `party ACTIVE activates both accounts and grants the bonus only to the current one`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val currentId = UUID.randomUUID()
        val savingsId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns listOf(
            pendingAccount(currentId, AccountType.CURRENT),
            pendingAccount(savingsId, AccountType.SAVINGS),
        )

        consumer(bonusEnabled = true).consume(activeEvent(partyId))

        coVerify { accountUseCase.activateAccount(currentId) }
        coVerify { accountUseCase.activateAccount(savingsId) }
        // One credit per CUSTOMER: the savings account activates dry.
        coVerify(exactly = 1) { welcomeBonusPort.grantWelcomeBonus(any(), any(), any()) }
        coVerify {
            welcomeBonusPort.grantWelcomeBonus(currentId, BigDecimal("100000.00"), "CZK")
        }
        // A successful grant also notifies the party (in-app feed + push).
        coVerify(exactly = 1) { notificationRequestPort.notifyIncomingCredit(partyId, BigDecimal("100000.00"), "CZK") }
    }

    @Test
    fun `welcome bonus exclusion affects only the configured party and leaves both its accounts active`(): Unit =
        runBlocking {
            val excludedPartyId = UUID.randomUUID()
            val excludedCurrentId = UUID.randomUUID()
            val excludedSavingsId = UUID.randomUUID()
            val otherPartyId = UUID.randomUUID()
            val otherCurrentId = UUID.randomUUID()
            val openedCommands = mutableListOf<OpenAccountCommand>()
            coEvery { accountUseCase.openAccount(capture(openedCommands)) } returns mockk(relaxed = true)
            coEvery { accountRepository.findByPartyId(excludedPartyId, any(), any()) } returnsMany listOf(
                emptyList(),
                listOf(
                    pendingAccount(excludedCurrentId),
                    pendingAccount(excludedSavingsId, AccountType.SAVINGS),
                ),
            )
            coEvery { accountRepository.findByPartyId(otherPartyId, any(), any()) } returns
                listOf(pendingAccount(otherCurrentId))

            val consumer = consumer(bonusEnabled = true, bonusExcludedPartyId = excludedPartyId)
            consumer.consume(createdEvent(excludedPartyId))

            assertThat(openedCommands.map { it.accountType }).containsExactly(AccountType.CURRENT, AccountType.SAVINGS)
            assertThat(openedCommands.map { it.idempotencyKey })
                .containsExactly("onboarding-account-$excludedPartyId", "onboarding-savings-$excludedPartyId")
            assertThat(openedCommands).allSatisfy {
                assertThat(it.partyId).isEqualTo(excludedPartyId)
                assertThat(it.currency.code).isEqualTo("CZK")
                assertThat(it.initialStatus).isEqualTo(AccountStatus.PENDING_ACTIVATION)
            }
            coVerify(exactly = 0) { accountUseCase.activateAccount(any()) }

            consumer.consume(activeEvent(excludedPartyId))
            coVerify(exactly = 0) { welcomeBonusPort.grantWelcomeBonus(any(), any(), any()) }
            coVerify(exactly = 0) { notificationRequestPort.notifyIncomingCredit(any(), any(), any()) }
            consumer.consume(activeEvent(otherPartyId))

            coVerify(exactly = 1) { accountUseCase.activateAccount(excludedCurrentId) }
            coVerify(exactly = 1) { accountUseCase.activateAccount(excludedSavingsId) }
            coVerify(exactly = 1) { accountUseCase.activateAccount(otherCurrentId) }
            coVerify(exactly = 1) { welcomeBonusPort.grantWelcomeBonus(any(), any(), any()) }
            coVerify(exactly = 1) { welcomeBonusPort.grantWelcomeBonus(otherCurrentId, BigDecimal("100000.00"), "CZK") }
            coVerify(exactly = 1) { notificationRequestPort.notifyIncomingCredit(any(), any(), any()) }
            coVerify(exactly = 1) {
                notificationRequestPort.notifyIncomingCredit(otherPartyId, BigDecimal("100000.00"), "CZK")
            }
        }

    @Test
    fun `party ACTIVE activates the account but skips the bonus when disabled`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val accountId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns listOf(pendingAccount(accountId))

        consumer(bonusEnabled = false).consume(activeEvent(partyId))

        coVerify { accountUseCase.activateAccount(accountId) }
        coVerify(exactly = 0) { welcomeBonusPort.grantWelcomeBonus(any(), any(), any()) }
        coVerify(exactly = 0) { notificationRequestPort.notifyIncomingCredit(any(), any(), any()) }
    }

    /**
     * Replaces `a failing welcome bonus does not propagate out of the consumer or notify`, which
     * asserted that a failed grant is swallowed because "the grant is best-effort". It is not: the
     * party goes ACTIVE exactly once, so there is no later event to retry on, and the customer
     * simply never receives the money — with an ERROR line as the only trace (#5698). The bonus now
     * retries — through consume()'s existing withBoundedRetry, not a second nested one — and then
     * propagates, so the record dead-letters and the grant can be re-driven.
     *
     * The notification that follows the grant IS best-effort and stays swallowed: by then the money
     * is booked, so the event is complete without it.
     */
    @Test
    fun `a failing welcome bonus propagates after retries so the record is dead-lettered`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val accountId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns listOf(pendingAccount(accountId))
        coEvery { welcomeBonusPort.grantWelcomeBonus(any(), any(), any()) } throws
            TransientDownstreamFailure()

        assertThrows<TransientDownstreamFailure> {
            runBlocking { consumer(bonusEnabled = true).consume(activeEvent(partyId)) }
        }

        coVerify { accountUseCase.activateAccount(accountId) }
        // MAX_PROJECTION_ATTEMPTS: consume()'s own retry loop is the only one on this path.
        coVerify(exactly = 4) { welcomeBonusPort.grantWelcomeBonus(any(), any(), any()) }
        // No bonus → no "you received money" notification.
        coVerify(exactly = 0) { notificationRequestPort.notifyIncomingCredit(any(), any(), any()) }
    }

    // ── GDPR Art. 17 ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `PARTY_ERASED anonymises legalName via anonymizeByPartyId`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.anonymizeByPartyId(partyId) } returns 2

        consumer(bonusEnabled = false).consume(erasedEvent(partyId))

        coVerify(exactly = 1) { accountRepository.anonymizeByPartyId(partyId) }
    }

    @Test
    fun `PARTY_ERASED anonymisation failure propagates after retries so the record is dead-lettered`(): Unit =
        runBlocking {
            val partyId = UUID.randomUUID()
            coEvery { accountRepository.anonymizeByPartyId(partyId) } throws RuntimeException("DB down")

            // A transient DB failure must NOT be swallowed — swallowing left the GDPR erasure
            // silently incomplete AND (on the account-open path) dropped the customer's account.
            // It now propagates so SmallRye dead-letters the record for replay.
            assertThatThrownBy {
                runBlocking { consumer(bonusEnabled = false).consume(erasedEvent(partyId)) }
            }.isInstanceOf(RuntimeException::class.java)

            // Retried up to the bound before giving up (idempotent projection, safe to re-run).
            coVerify(exactly = 4) { accountRepository.anonymizeByPartyId(partyId) }
        }

    // ── Poison pill vs transient failure ──────────────────────────────────────────────────────

    @Test
    fun `a malformed event is dropped as a poison pill without touching the projection`(): Unit = runBlocking {
        // Must NOT throw (that would nack an unprocessable event to the DLQ forever) and must not
        // attempt any projection.
        consumer(bonusEnabled = false).consume("}{ not json")
        consumer(bonusEnabled = false).consume("""{"eventType":"PARTY_CREATED","partyId":"not-a-uuid"}""")

        coVerify(exactly = 0) { accountRepository.findByPartyId(any(), any(), any()) }
        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
    }

    @Test
    fun `a transient projection failure on PARTY_CREATED retries then propagates for dead-lettering`(): Unit =
        runBlocking {
            val partyId = UUID.randomUUID()
            coEvery { accountRepository.findByPartyId(partyId, any(), any()) } throws
                RuntimeException("sanctions screening unavailable")

            // A well-formed event we could not project yet must NOT be acked-and-dropped — it
            // propagates after a bounded retry so the record is dead-lettered, never lost.
            assertThatThrownBy {
                runBlocking { consumer(bonusEnabled = false).consume(createdEvent(partyId)) }
            }.isInstanceOf(RuntimeException::class.java)

            coVerify(exactly = 4) { accountRepository.findByPartyId(partyId, any(), any()) }
        }

    @Test
    fun `an unknown event type is a no-op ack, not a poison pill`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        val unknown = """{"eventType":"PARTY_MERGED","partyId":"$partyId","occurredAt":"2026-06-28T10:00:00Z"}"""

        // Parses fine, dispatch has no branch for it → nothing happens, no throw.
        consumer(bonusEnabled = false).consume(unknown)

        coVerify(exactly = 0) { accountUseCase.openAccount(any()) }
        coVerify(exactly = 0) { accountRepository.anonymizeByPartyId(any()) }
    }

    private fun erasedEvent(partyId: UUID) =
        """{"eventType":"PARTY_ERASED","partyId":"$partyId","occurredAt":"2026-06-28T10:00:00Z"}"""

    private fun statusEvent(partyId: UUID, status: String, eventType: String = "KYC_STATUS_CHANGED") =
        """{"eventType":"$eventType","partyId":"$partyId","partyType":"INDIVIDUAL","status":"$status",""" +
            """"legalName":"Jan Novák","occurredAt":"2026-11-11T08:00:00Z"}"""

    @Test
    fun `a party that loses its standing has its accounts frozen, on either status envelope`(): Unit = runBlocking {
        val suspended = UUID.randomUUID()
        val closed = UUID.randomUUID()

        consumer(bonusEnabled = false).consume(statusEvent(suspended, "SUSPENDED"))
        consumer(bonusEnabled = false).consume(statusEvent(closed, "CLOSED", eventType = "PARTY_UPDATED"))

        coVerify(exactly = 1) { partyStanding.freezeAccountsOf(suspended, "SUSPENDED") }
        coVerify(exactly = 1) { partyStanding.freezeAccountsOf(closed, "CLOSED") }
        coVerify(exactly = 0) { partyStanding.restoreAccountsOf(any()) }
    }

    @Test
    fun `a party that is ACTIVE again has its party freezes lifted`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { accountRepository.findByPartyId(partyId, any(), any()) } returns emptyList()

        consumer(bonusEnabled = false).consume(statusEvent(partyId, "ACTIVE"))

        coVerify(exactly = 1) { partyStanding.restoreAccountsOf(partyId) }
        coVerify(exactly = 0) { partyStanding.freezeAccountsOf(any(), any()) }
    }

    @Test
    fun `a status that says nothing about standing touches no account`(): Unit = runBlocking {
        listOf("PENDING_KYC", "MERGED", "", "SOMETHING_NEW").forEach { status ->
            consumer(bonusEnabled = false).consume(statusEvent(UUID.randomUUID(), status))
        }

        coVerify(exactly = 0) { partyStanding.freezeAccountsOf(any(), any()) }
        coVerify(exactly = 0) { partyStanding.restoreAccountsOf(any()) }
    }

    @Test
    fun `a freeze that cannot be written is not swallowed`(): Unit = runBlocking {
        val partyId = UUID.randomUUID()
        coEvery { partyStanding.freezeAccountsOf(partyId, any()) } throws TransientDownstreamFailure()

        val suspension = statusEvent(partyId, "SUSPENDED")

        assertThatThrownBy { runBlocking { consumer(bonusEnabled = false).consume(suspension) } }
            .isInstanceOf(TransientDownstreamFailure::class.java)
    }
}
