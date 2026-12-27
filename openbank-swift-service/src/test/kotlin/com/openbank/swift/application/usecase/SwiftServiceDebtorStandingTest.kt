// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.ScreeningRole
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.swift.application.port.`in`.SendSwiftCommand
import com.openbank.swift.application.port.out.AccountStandingPort
import com.openbank.swift.application.port.out.AmlCasePort
import com.openbank.swift.application.port.out.DebtorStanding
import com.openbank.swift.application.port.out.DebtorStandingOutcome
import com.openbank.swift.application.port.out.RescheduleOutcome
import com.openbank.swift.application.port.out.SanctionsScreeningPort
import com.openbank.swift.application.port.out.SchemeGatewayPort
import com.openbank.swift.application.port.out.SchemeGatewayUnavailableException
import com.openbank.swift.application.port.out.SchemeMessageCheckFailedException
import com.openbank.swift.application.port.out.SchemeSubmissionOutcome
import com.openbank.swift.application.port.out.ScreenedName
import com.openbank.swift.application.port.out.ScreeningUnavailableException
import com.openbank.swift.application.port.out.SettlementOutcome
import com.openbank.swift.application.port.out.SettlementPort
import com.openbank.swift.application.port.out.SwiftDebtorStandingMetrics
import com.openbank.swift.application.port.out.SwiftDebtorStandingRetryPort
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.application.port.out.SwiftSettlementRedrivePort
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftMessageType
import com.openbank.swift.domain.model.SwiftPriority
import com.openbank.swift.domain.model.SwiftStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * The release path of an MT103 with the REAL debtor standing check (#15724): what may stop a message
 * before the scheme claim, and what must never touch one that was already claimed.
 */
class SwiftServiceDebtorStandingTest {

    private val repo = mockk<SwiftRepository>()
    private val schemeGatewayPort = mockk<SchemeGatewayPort>()
    private val settlementPort = mockk<SettlementPort>()
    private val objectMapper = ObjectMapper().apply { findAndRegisterModules() }
    private val screeningPort = mockk<SanctionsScreeningPort>().also {
        coEvery { it.screen(any(), any(), any()) } answers {
            ScreenedName(
                ScreeningResult(firstArg(), secondArg(), ScreeningMatchStatus.CLEAR, 0.0, null),
                truncated = false,
            )
        }
    }
    private val amlCasePort = mockk<AmlCasePort>().also { coEvery { it.openCase(any()) } returns Unit }
    private val clock = Clock.fixed(Instant.parse("2024-01-15T12:00:00Z"), ZoneOffset.UTC)
    private val screeningCases = InMemoryScreeningCases()
    private val standingPort = mockk<AccountStandingPort>().also {
        coEvery { it.debtorStanding(any()) } returns DebtorStanding.ALLOWED
    }
    private val standingRetry = mockk<SwiftDebtorStandingRetryPort>(relaxed = true)
    private val outcomes = mutableListOf<DebtorStandingOutcome>()
    private val policy = DebtorStandingRetryPolicy(
        base = Duration.ofMinutes(1),
        max = Duration.ofMinutes(4),
        maxRetries = 3,
        deadline = Duration.ofMinutes(15),
        lease = Duration.ofMinutes(5),
        valueDateTolerance = 1,
    )
    private val standing = SwiftDebtorStanding(
        standingPort,
        standingRetry,
        repo,
        object : SwiftDebtorStandingMetrics {
            override fun record(outcome: DebtorStandingOutcome) {
                outcomes += outcome
            }
        },
        objectMapper,
        clock,
        policy,
    )
    private val serviceWithFlag = SwiftService(
        repo,
        settlementPort,
        objectMapper,
        clock,
        mockk<SwiftSettlementRedrivePort>(),
        SwiftSanctionsScreening(
            screeningPort,
            SwiftScreeningCases(screeningCases, amlCasePort, repo, objectMapper, clock),
        ),
        schemeSubmissionEnabled = true,
    ).also { it.schemeDispatch = SwiftSchemeDispatch(repo, schemeGatewayPort, objectMapper, clock, standing) }

    @BeforeEach
    fun stubDispatchClaim() {
        coEvery { repo.claimSchemeDispatch(any(), any()) } returns true
        coEvery { repo.findById(any()) } returns null
    }

    @Test
    fun `the debtor check is the last step before the scheme claim`(): Unit = runBlocking {
        accepted()
        serviceWithFlag.send(command())
        coVerifyOrder {
            screeningPort.screen(any(), ScreeningRole.CREDITOR, any())
            standingPort.debtorStanding(ACCOUNT_ID)
            repo.claimSchemeDispatch(any(), any())
            schemeGatewayPort.submit(any())
        }
        assertThat(outcomes).containsExactly(DebtorStandingOutcome.ALLOWED)
    }

    @Test
    fun `an account that may not be debited is rejected without claim, submission or booking`(): Unit = runBlocking {
        accepted()
        coEvery { standingPort.debtorStanding(any()) } returns DebtorStanding.REFUSED
        val event = slot<OutboxMessage>()
        coEvery { repo.rejectUndispatched(any(), capture(event)) } answers { firstArg() }

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(result.rejectionReason).isEqualTo("PAYMENT_NOT_EXECUTED")
        assertThat(objectMapper.readTree(event.captured.payload).path("status").asText()).isEqualTo("REJECTED")
        assertNothingSent()
        assertThat(outcomes).containsExactly(DebtorStandingOutcome.REFUSED)
    }

    @Test
    fun `no standing answer keeps the MT103 unsent and schedules a retry`(): Unit = runBlocking {
        accepted()
        coEvery { standingPort.debtorStanding(any()) } returns DebtorStanding.UNAVAILABLE
        coEvery { standingRetry.defer(any(), any(), any()) } returns
            RescheduleOutcome(0, Instant.parse("2024-01-15T12:01:00Z"), exhausted = false)

        assertThat(serviceWithFlag.send(command()).status).isEqualTo(SwiftStatus.VALIDATED)

        coVerify(exactly = 1) { standingRetry.defer(any(), Instant.now(clock), policy.toBackoff()) }
        coVerify(exactly = 0) { repo.rejectUndispatched(any(), any()) }
        assertNothingSent()
    }

    @Test
    fun `exhausted retries reject as a technical problem, not as a refusal`(): Unit = runBlocking {
        coEvery { standingPort.debtorStanding(any()) } returns DebtorStanding.UNAVAILABLE
        coEvery { standingRetry.defer(any(), any(), any()) } returns RescheduleOutcome(3, null, exhausted = true)
        coEvery { repo.rejectUndispatched(any(), any()) } answers { firstArg() }

        val result = serviceWithFlag.release(message(UUID.randomUUID(), SwiftStatus.VALIDATED))

        assertThat(result.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(result.rejectionReason).isEqualTo("TECHNICAL_ERROR")
        assertNothingSent()
        assertThat(outcomes)
            .containsExactly(DebtorStandingOutcome.UNAVAILABLE, DebtorStandingOutcome.EXHAUSTED)
    }

    @Test
    fun `a message already claimed for the scheme is not checked and not rejected`(): Unit = runBlocking {
        coEvery { standingPort.debtorStanding(any()) } returns DebtorStanding.REFUSED
        val claimed = message(UUID.randomUUID(), SwiftStatus.VALIDATED).copy(schemeDispatchedAt = Instant.now(clock))

        assertThat(serviceWithFlag.release(claimed)).isEqualTo(claimed)

        coVerify(exactly = 0) { standingPort.debtorStanding(any()) }
        coVerify(exactly = 0) { repo.rejectUndispatched(any(), any()) }
        assertNothingSent()
    }

    @Test
    fun `the settlement re-drive of a sent MT103 never asks for standing`(): Unit = runBlocking {
        coEvery { standingPort.debtorStanding(any()) } returns DebtorStanding.REFUSED
        coEvery { settlementPort.settle(any()) } returns SettlementOutcome(true, UUID.randomUUID())
        coEvery { repo.completeBooking(any(), any(), any()) } answers { firstArg() }

        val attempt = serviceWithFlag.settleAccepted(message(UUID.randomUUID(), SwiftStatus.SENT))

        assertThat(attempt.message.status).isEqualTo(SwiftStatus.COMPLETED)
        coVerify(exactly = 0) { standingPort.debtorStanding(any()) }
    }

    @Test
    fun `a stored MT103 without an ordering account id is rejected, never sent`(): Unit = runBlocking {
        coEvery { repo.rejectUndispatched(any(), any()) } answers { firstArg() }
        val stored = message(UUID.randomUUID(), SwiftStatus.VALIDATED).copy(orderingCustomerAccountId = null)

        assertThat(serviceWithFlag.release(stored).status).isEqualTo(SwiftStatus.REJECTED)
        coVerify(exactly = 0) { standingPort.debtorStanding(any()) }
        assertNothingSent()
    }

    @Test
    fun `an MT103 without an ordering account id is refused before anything is stored`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        assertThatThrownBy {
            runBlocking { serviceWithFlag.send(command().copy(orderingCustomerAccountId = null)) }
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("orderingCustomerAccountId")
        coVerify(exactly = 0) { repo.save(any(), any()) }
        assertNothingSent()
    }

    @Test
    fun `a message screening holds is recorded and not sent`(): Unit = runBlocking {
        coEvery { screeningPort.screen(any(), any(), any()) } throws
            ScreeningUnavailableException(RuntimeException("down"))
        val held = message(UUID.randomUUID(), SwiftStatus.VALIDATED)
        assertThat(serviceWithFlag.release(held)).isEqualTo(held)
        assertThat(screeningCases.stored.values.map { it.messageId }).containsExactly(held.id)
        assertNothingSent()
    }

    @Test
    fun `a scheme call that proved nothing was sent reopens the message for the bounded retry`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } throws
            SchemeGatewayUnavailableException(RuntimeException("connection refused"), requestLeftThisProcess = false)

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 1) { standingRetry.reopen(result.id, Instant.now(clock), policy.toBackoff()) }
        assertThat(outcomes).containsExactly(DebtorStandingOutcome.ALLOWED, DebtorStandingOutcome.REOPENED)
        coVerify(exactly = 1) { schemeGatewayPort.submit(any()) }
    }

    /** A broken validator says nothing about the message, so it must not use up the retries that reject it. */
    @Test
    fun `a message that could not be checked starts over and is never rejected for it`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } answers {
            throw SchemeMessageCheckFailedException(firstArg<SwiftMessage>().id, IllegalStateException("no validator"))
        }

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        val now = Instant.now(clock)
        coVerify(exactly = 1) { standingRetry.restart(result.id, now, now.plus(Duration.ofMinutes(4))) }
        coVerify(exactly = 0) { standingRetry.reopen(any(), any(), any()) }
        coVerify(exactly = 0) { repo.saveWithOutbox(any(), any()) }
        assertThat(outcomes).containsExactly(DebtorStandingOutcome.ALLOWED, DebtorStandingOutcome.MESSAGE_CHECK_FAILED)
    }

    @Test
    fun `a scheme call that may have been sent keeps the claim`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } throws
            SchemeGatewayUnavailableException(RuntimeException("timeout"), requestLeftThisProcess = true)

        assertThat(serviceWithFlag.send(command()).status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 0) { standingRetry.reopen(any(), any(), any()) }
    }

    @Test
    fun `a message that already carries a dispatch claim is not submitted again`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
        coEvery { repo.claimSchemeDispatch(any(), any()) } returns false
        coEvery { repo.findById(any()) } answers {
            // The winner of the claim is the row that must be returned, still unsent from this caller.
            null
        }

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
    }

    @Test
    fun `a retry after the deadline rejects without asking or sending, one before it asks`(): Unit = runBlocking {
        accepted()
        coEvery { repo.rejectUndispatched(any(), any()) } answers { firstArg() }
        val retries = SwiftDebtorStandingRetryService(standingRetry, repo, serviceWithFlag, standing, policy, clock)
        coEvery { standingRetry.claim(any(), any(), any()) } returns 1
        val now = Instant.now(clock)
        val stored = message(UUID.randomUUID(), SwiftStatus.VALIDATED)

        coEvery { repo.findById(stored.id) } returns stored.copy(createdAt = now.minus(Duration.ofMinutes(16)))
        val late = checkNotNull(retries.retry(stored.id))
        assertThat(late.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(late.rejectionReason).isEqualTo("TECHNICAL_ERROR")
        coVerify(exactly = 0) { standingPort.debtorStanding(any()) }
        assertNothingSent()

        coEvery { repo.findById(stored.id) } returns stored.copy(createdAt = now.minus(Duration.ofMinutes(14)))
        retries.retry(stored.id)
        coVerify(exactly = 1) { standingPort.debtorStanding(ACCOUNT_ID) }
        coVerify(exactly = 1) { schemeGatewayPort.submit(any()) }
    }

    /** Everything after the debtor check would succeed, so only that check can stop the message. */
    private fun accepted() {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(any(), any()) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } returns SchemeSubmissionOutcome(true, null, "<pacs.008/>")
        coEvery { repo.acceptForBooking(any(), any()) } answers { firstArg() }
        coEvery { settlementPort.settle(any()) } returns SettlementOutcome(true, UUID.randomUUID())
        coEvery { repo.completeBooking(any(), any(), any()) } answers { firstArg() }
    }

    private fun assertNothingSent() {
        coVerify(exactly = 0) { repo.claimSchemeDispatch(any(), any()) }
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 0) { settlementPort.settle(any()) }
    }

    private fun command() = SendSwiftCommand(
        idempotencyKey = "idem-1",
        messageType = SwiftMessageType.MT103,
        senderBic = "ABCDEFGH",
        receiverBic = "IJKLMNOP",
        transactionReference = "TRX-001",
        relatedReference = null,
        valueDate = "20260527",
        amount = SwiftMessage.moneyOfMinorUnits(1000, "EUR"),
        orderingCustomerAccount = "DE89370400440532013000",
        orderingCustomerAccountId = ACCOUNT_ID,
        orderingCustomerName = "Alice",
        beneficiaryAccount = "GB33BUKB20201555555555",
        beneficiaryName = "Bob",
        remittanceInfo = "Invoice 1",
        chargeCode = "SHA",
        priority = SwiftPriority.NORMAL,
    )

    private fun message(id: UUID, status: SwiftStatus) = SwiftMessage(
        id = id,
        idempotencyKey = "idem-1",
        messageType = SwiftMessageType.MT103,
        senderBic = "ABCDEFGH",
        receiverBic = "IJKLMNOP",
        transactionReference = "TRX-001",
        relatedReference = null,
        valueDate = "20260527",
        amount = SwiftMessage.moneyOfMinorUnits(1000, "EUR"),
        orderingCustomerAccount = "DE89370400440532013000",
        orderingCustomerAccountId = ACCOUNT_ID,
        orderingCustomerName = "Alice",
        beneficiaryAccount = "GB33BUKB20201555555555",
        beneficiaryName = "Bob",
        remittanceInfo = "Invoice 1",
        chargeCode = "SHA",
        priority = SwiftPriority.NORMAL,
        status = status,
        rawMt = null,
        ackReceivedAt = null,
        rejectionReason = null,
        createdAt = Instant.parse("2026-05-27T00:00:00Z"),
        updatedAt = Instant.parse("2026-05-27T00:00:00Z"),
    )

    private companion object {
        val ACCOUNT_ID: UUID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
    }
}
