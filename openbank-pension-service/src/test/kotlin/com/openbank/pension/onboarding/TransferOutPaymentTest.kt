// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.onboarding

import com.openbank.pension.application.onboarding.ConcurrentModificationException
import com.openbank.pension.application.onboarding.IntegrationUnavailableException
import com.openbank.pension.application.onboarding.OnboardingApplicationRepository
import com.openbank.pension.application.onboarding.OnboardingService
import com.openbank.pension.application.onboarding.PensionOrchestrator
import com.openbank.pension.application.onboarding.SignatureVerificationPort
import com.openbank.pension.application.onboarding.TransactionRunner
import com.openbank.pension.application.onboarding.TransferCounterpartyPort
import com.openbank.pension.application.onboarding.TransferPaymentUnresolvedException
import com.openbank.pension.application.onboarding.TransferRequestRepository
import com.openbank.pension.application.onboarding.TransferService
import com.openbank.pension.application.port.out.FundAdministrationPort
import com.openbank.pension.application.port.out.ParticipantNotifier
import com.openbank.pension.application.port.out.PensionContractRepository
import com.openbank.pension.application.port.out.Redemption
import com.openbank.pension.application.port.out.TransferInBookingPort
import com.openbank.pension.domain.model.ContractStatus
import com.openbank.pension.domain.model.PensionContract
import com.openbank.pension.domain.pack.JurisdictionPackRegistry
import com.openbank.pension.domain.transfer.Compensation
import com.openbank.pension.domain.transfer.Counterparty
import com.openbank.pension.domain.transfer.TransferDirection
import com.openbank.pension.domain.transfer.TransferOrigin
import com.openbank.pension.domain.transfer.TransferRequest
import com.openbank.pension.domain.transfer.TransferStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * A transfer-out payment is claimed before the counterparty call (#19361). A failed write after
 * that payment is retried and reverses nothing. A failure before the claim still compensates.
 */
class TransferOutPaymentTest {

    private val now = Instant.parse("2026-12-22T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val transfers = MemoryTransfers()
    private val payments = mutableListOf<UUID>()
    private val reversals = mutableListOf<String>()
    private val contracts = mockk<PensionContractRepository>()
    private val counterparty = mockk<TransferCounterpartyPort>()
    private val funds = mockk<FundAdministrationPort>()

    private val service = TransferService(
        transfers = transfers,
        applications = mockk<OnboardingApplicationRepository>(),
        contracts = contracts,
        packs = mockk<JurisdictionPackRegistry>(),
        counterparties = counterparty,
        funds = funds,
        signatures = mockk<SignatureVerificationPort>(),
        orchestrator = mockk<PensionOrchestrator>(),
        onboarding = mockk<OnboardingService>(),
        transferInBooking = mockk<TransferInBookingPort>(),
        tx = ImmediateTransactions,
        clock = clock,
        notifier = mockk<ParticipantNotifier>(relaxed = true),
    )

    @Test
    fun `a failed write after the payment is retried, pays once and reverses nothing`(): Unit = runBlocking {
        val transfer = valuatedOut()
        transfers.save(transfer)
        stubPayment()
        stubContract(transfer.contractId)
        transfers.failNextSettlement = true

        assertThrows<TransferPaymentUnresolvedException> { runBlocking { service.settleOut(transfer.id) } }
        assertThat(payments).containsExactly(transfer.id)
        assertThat(transfers.findById(transfer.id)?.status).isEqualTo(TransferStatus.VALUATED)
        assertThat(transfers.findById(transfer.id)?.paymentIntentAt).isNotNull()

        assertThrows<TransferPaymentUnresolvedException> {
            runBlocking { service.compensateOut(transfer.id, "settlement write failed") }
        }
        assertThat(reversals).isEmpty()
        assertThat(transfers.findById(transfer.id)?.status).isEqualTo(TransferStatus.VALUATED)

        service.settleOut(transfer.id)
        assertThat(payments).containsExactly(transfer.id)
        assertThat(transfers.findById(transfer.id)?.status).isEqualTo(TransferStatus.COMPLETED)
        coVerify(exactly = 0) { funds.reverseRedemption(any(), any(), any()) }
    }

    @Test
    fun `a local refusal before the payment leaves clears the claim so compensation can reverse`(): Unit = runBlocking {
        val transfer = valuatedOut()
        transfers.save(transfer)
        coEvery { counterparty.payTransferOut(any(), any()) } throws
            IntegrationUnavailableException("TransferCounterpartyPort is not integrated in this environment yet")
        coEvery { funds.reverseRedemption(transfer.contractId, any(), transfer.currency) } answers {
            reversals += secondArg<Redemption>().reference
        }

        assertThrows<IntegrationUnavailableException> { runBlocking { service.settleOut(transfer.id) } }
        assertThat(payments).isEmpty()
        assertThat(transfers.findById(transfer.id)?.paymentIntentAt).isNull()
        assertThat(transfers.findById(transfer.id)?.status).isEqualTo(TransferStatus.VALUATED)

        service.compensateOut(transfer.id, "counterparty is not integrated")
        assertThat(reversals).containsExactly("redemption-1")
        assertThat(transfers.findById(transfer.id)?.status).isEqualTo(TransferStatus.FAILED)
    }

    @Test
    fun `a payment whose outcome is unknown keeps the claim and is not paid twice on retry`(): Unit = runBlocking {
        val transfer = valuatedOut()
        transfers.save(transfer)
        stubContract(transfer.contractId)
        var calls = 0
        coEvery { counterparty.payTransferOut(any(), any()) } answers {
            val request = firstArg<TransferRequest>()
            check(request.paymentIntentAt != null)
            calls += 1
            if (calls == 1) error("counterparty timed out")
            if (request.id !in payments) payments += request.id
            "pay-${request.id}"
        }

        assertThrows<TransferPaymentUnresolvedException> { runBlocking { service.settleOut(transfer.id) } }
        assertThat(transfers.findById(transfer.id)?.paymentIntentAt).isNotNull()
        assertThrows<TransferPaymentUnresolvedException> {
            runBlocking { service.compensateOut(transfer.id, "payment outcome unknown") }
        }
        assertThat(reversals).isEmpty()

        service.settleOut(transfer.id)
        assertThat(payments).containsExactly(transfer.id)
        assertThat(calls).isEqualTo(2)
        assertThat(transfers.findById(transfer.id)?.status).isEqualTo(TransferStatus.COMPLETED)
        coVerify(exactly = 0) { funds.reverseRedemption(any(), any(), any()) }
    }

    @Test
    fun `a later local refusal keeps a claim left by an unknown payment`(): Unit = runBlocking {
        val transfer = valuatedOut()
        transfers.save(transfer)
        var calls = 0
        coEvery { counterparty.payTransferOut(any(), any()) } answers {
            calls += 1
            if (calls == 1) error("counterparty timed out")
            throw IntegrationUnavailableException("TransferCounterpartyPort is not integrated in this environment yet")
        }

        assertThrows<TransferPaymentUnresolvedException> { runBlocking { service.settleOut(transfer.id) } }
        assertThat(transfers.findById(transfer.id)?.paymentIntentAt).isNotNull()

        assertThrows<TransferPaymentUnresolvedException> { runBlocking { service.settleOut(transfer.id) } }
        assertThat(calls).isEqualTo(2)
        assertThat(transfers.findById(transfer.id)?.paymentIntentAt).isNotNull()
        assertThat(transfers.findById(transfer.id)?.status).isEqualTo(TransferStatus.VALUATED)

        assertThrows<TransferPaymentUnresolvedException> {
            runBlocking { service.compensateOut(transfer.id, "payment outcome unknown") }
        }
        assertThat(reversals).isEmpty()
        coVerify(exactly = 0) { funds.reverseRedemption(any(), any(), any()) }
    }

    @Test
    fun `a transfer that was never paid is still compensated`(): Unit = runBlocking {
        val transfer = valuatedOut()
        transfers.save(transfer)
        coEvery { funds.reverseRedemption(transfer.contractId, any(), transfer.currency) } answers {
            reversals += secondArg<Redemption>().reference
        }

        service.compensateOut(transfer.id, "redemption recorded, payment never claimed")

        assertThat(payments).isEmpty()
        assertThat(reversals).containsExactly("redemption-1")
        val stored = transfers.findById(transfer.id)
        assertThat(stored?.status).isEqualTo(TransferStatus.FAILED)
        assertThat(stored?.compensation).isEqualTo(Compensation.REDEMPTION_REVERSED)
    }

    @Test
    fun `compensate that read before the claim does not reverse after settle claims`(): Unit = runBlocking {
        val transfer = valuatedOut()
        transfers.save(transfer)
        stubPayment()
        stubContract(transfer.contractId)
        coEvery { funds.reverseRedemption(any(), any(), any()) } answers {
            reversals += secondArg<Redemption>().reference
        }
        // Compensation has decided from a row with no claim. Settlement claims and pays before the reservation write.
        transfers.beforeCompensationReserve = {
            service.settleOut(transfer.id)
        }

        service.compensateOut(transfer.id, "transfer-out failed: activity timeout")

        assertThat(payments).containsExactly(transfer.id)
        assertThat(reversals).isEmpty()
        assertThat(transfers.findById(transfer.id)?.status).isEqualTo(TransferStatus.COMPLETED)
        coVerify(exactly = 0) { funds.reverseRedemption(any(), any(), any()) }
    }

    @Test
    fun `a compensated transfer is not paid by a late settle`(): Unit = runBlocking {
        val transfer = valuatedOut()
        transfers.save(transfer)
        coEvery { funds.reverseRedemption(transfer.contractId, any(), transfer.currency) } answers {
            reversals += secondArg<Redemption>().reference
        }
        coEvery { counterparty.payTransferOut(any(), any()) } answers {
            payments += firstArg<TransferRequest>().id
            "pay-${firstArg<TransferRequest>().id}"
        }

        service.compensateOut(transfer.id, "redemption recorded, payment never claimed")
        assertThrows<TransferPaymentUnresolvedException> { service.settleOut(transfer.id) }

        assertThat(payments).isEmpty()
        assertThat(reversals).containsExactly("redemption-1")
        assertThat(transfers.findById(transfer.id)?.status).isEqualTo(TransferStatus.FAILED)
    }

    private fun stubPayment() {
        coEvery { counterparty.payTransferOut(any(), any()) } answers {
            val request = firstArg<TransferRequest>()
            // The claim is stored before the call, and a retry of the same transfer is one payment.
            check(request.paymentIntentAt != null)
            if (request.id !in payments) payments += request.id
            "pay-${request.id}"
        }
    }

    private fun stubContract(contractId: UUID) {
        val contract = mockk<PensionContract>()
        coEvery { contracts.findById(contractId) } returns contract
        coEvery { contract.status } returns ContractStatus.ACTIVE
        coEvery { contract.requestTermination(any()) } returns contract
        coEvery { contract.markTransferredOut(any()) } returns contract
        coEvery { contracts.save(contract) } returns contract
    }

    private fun valuatedOut(): TransferRequest {
        val requested = TransferRequest.request(
            direction = TransferDirection.OUT,
            origin = TransferOrigin.PARTICIPANT,
            contractId = UUID.randomUUID(),
            partyId = UUID.randomUUID(),
            counterparty = Counterparty("P2", "Receiving", "C-1"),
            currency = "CZK",
            signatureRef = "sca-1",
            deadline = LocalDate.parse("2026-12-31"),
            now = now,
        )
        return requested.valuated(BigDecimal("1000.00"), BigDecimal.ZERO, now)
            .copy(redemptionRef = "redemption-1", status = TransferStatus.VALUATED)
    }

    private object ImmediateTransactions : TransactionRunner {
        override suspend fun <T> inTransaction(block: suspend () -> T): T = block()
    }

    private class MemoryTransfers : TransferRequestRepository {
        private val rows = mutableMapOf<UUID, TransferRequest>()
        var failNextSettlement = false
        var beforeCompensationReserve: (suspend () -> Unit)? = null

        override suspend fun save(request: TransferRequest): TransferRequest {
            val interleave = beforeCompensationReserve
            val reservingCompensation =
                request.compensationIntentAt != null &&
                    request.status == TransferStatus.VALUATED &&
                    request.paymentIntentAt == null
            if (interleave != null && reservingCompensation) {
                beforeCompensationReserve = null
                interleave()
            }
            if (failNextSettlement && request.status == TransferStatus.SETTLED) {
                failNextSettlement = false
                throw ConcurrentModificationException("transfer ${request.id} changed concurrently")
            }
            val existing = rows[request.id]
            if (existing == null) {
                if (request.version != 0L) {
                    throw ConcurrentModificationException("transfer ${request.id} changed concurrently")
                }
            } else if (existing.version != request.version) {
                throw ConcurrentModificationException("transfer ${request.id} changed concurrently")
            }
            val stored = request.copy(version = request.version + 1)
            rows[request.id] = stored
            return stored
        }

        override suspend fun findById(id: UUID): TransferRequest? = rows[id]

        override suspend fun findByContract(contractId: UUID): List<TransferRequest> =
            rows.values.filter { it.contractId == contractId }

        override suspend fun findByStatus(status: TransferStatus?, limit: Int): List<TransferRequest> =
            rows.values.filter { status == null || it.status == status }.take(limit)

        override suspend fun findByParty(
            partyId: UUID,
            direction: TransferDirection?,
            statuses: Set<TransferStatus>?,
            limit: Int,
        ): List<TransferRequest> = rows.values.filter { row ->
            row.partyId == partyId &&
                (direction == null || row.direction == direction) &&
                (statuses == null || row.status in statuses)
        }.take(limit)
    }
}
