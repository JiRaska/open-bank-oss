// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.ScreeningRole
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.swift.application.port.`in`.SendSwiftCommand
import com.openbank.swift.application.port.out.AccountStandingPort
import com.openbank.swift.application.port.out.AmlCasePort
import com.openbank.swift.application.port.out.DebtorStanding
import com.openbank.swift.application.port.out.DebtorStandingOutcome
import com.openbank.swift.application.port.out.OpenAmlCaseCommand
import com.openbank.swift.application.port.out.RescheduleOutcome
import com.openbank.swift.application.port.out.SanctionsScreeningPort
import com.openbank.swift.application.port.out.SchemeGatewayPort
import com.openbank.swift.application.port.out.SchemeGatewayUnavailableException
import com.openbank.swift.application.port.out.SchemeSubmissionOutcome
import com.openbank.swift.application.port.out.ScreeningUnavailableException
import com.openbank.swift.application.port.out.SettlementOutcome
import com.openbank.swift.application.port.out.SettlementPort
import com.openbank.swift.application.port.out.SettlementUnavailableException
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class SwiftServiceTest {

    private val repo = mockk<SwiftRepository>()
    private val schemeGatewayPort = mockk<SchemeGatewayPort>()
    private val settlementPort = mockk<SettlementPort>()
    private val objectMapper = ObjectMapper().apply { findAndRegisterModules() }
    private val redrive = mockk<SwiftSettlementRedrivePort>().also {
        coEvery { it.stop(any(), any(), any()) } returns true
    }
    private val screeningPort = mockk<SanctionsScreeningPort>().also {
        coEvery { it.screen(any(), any(), any()) } answers {
            ScreeningResult(firstArg(), secondArg(), ScreeningMatchStatus.CLEAR, 0.0, null)
        }
    }
    private val amlCasePort = mockk<AmlCasePort>().also { coEvery { it.openCase(any()) } returns Unit }
    private val screening = SwiftSanctionsScreening(screeningPort, amlCasePort)
    private val clock = Clock.fixed(Instant.parse("2024-01-15T12:00:00Z"), ZoneOffset.UTC)
    private val standingPort = mockk<AccountStandingPort>().also {
        coEvery { it.debtorStanding(any()) } returns DebtorStanding.ALLOWED
    }
    private val standingRetry = mockk<SwiftDebtorStandingRetryPort>(relaxed = true)
    private val outcomes = mutableListOf<DebtorStandingOutcome>()
    private val policy = DebtorStandingRetryPolicy(Duration.ofMinutes(1), Duration.ofMinutes(15), 6)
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
    private val service = SwiftService(
        repo,
        settlementPort,
        objectMapper,
        clock,
        redrive,
        screening,
        schemeSubmissionEnabled = false,
    )
    private val serviceWithFlag = SwiftService(
        repo,
        settlementPort,
        objectMapper,
        clock,
        redrive,
        screening,
        schemeSubmissionEnabled = true,
    ).also { wireDispatch(it) }

    init {
        wireDispatch(service)
    }

    private fun wireDispatch(target: SwiftService) {
        target.schemeDispatch = SwiftSchemeDispatch(repo, schemeGatewayPort, objectMapper, clock, standing)
    }

    @BeforeEach
    fun stubDispatchClaim() {
        coEvery { repo.claimSchemeDispatch(any(), any()) } returns true
        coEvery { repo.clearSchemeDispatch(any()) } returns Unit
        coEvery { repo.findById(any()) } returns null
    }

    @Test
    fun `send is idempotent`(): Unit = runBlocking {
        val existing =
            message(id = UUID.fromString("00000000-0000-0000-0000-000000000010"), status = SwiftStatus.VALIDATED)
        coEvery { repo.findByIdempotencyKey("idem-1") } returns existing

        val result = service.send(command())

        assertThat(result).isEqualTo(existing)
        coVerify(exactly = 0) { repo.save(any()) }
    }

    @Test
    fun `send validates and throws IllegalArgumentException on invalid BIC`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null

        assertThatThrownBy { runBlocking { service.send(command(senderBic = "ABC123")) } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("SWIFT validation failed")
            .hasMessageContaining("Invalid sender BIC: ABC123")

        coVerify(exactly = 0) { repo.save(any()) }
    }

    @Test
    fun `send rejects YYYY-MM-DD valueDate format with IllegalArgumentException`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null

        assertThatThrownBy { runBlocking { service.send(command(valueDate = "2026-05-27")) } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("SWIFT validation failed")
            .hasMessageContaining("Invalid valueDate '2026-05-27': must be YYYYMMDD")

        coVerify(exactly = 0) { repo.save(any()) }
    }

    @Test
    fun `acknowledge transitions to ACKNOWLEDGED and publishes the status change`(): Unit = runBlocking {
        // #8718: the transition used to go through the plain `save`, so nothing downstream --
        // audit-service included -- ever learned an operator had acknowledged. `saveWithOutbox`
        // is the atomic form: no state change without its event, no event without the change.
        val id = UUID.fromString("00000000-0000-0000-0000-000000000011")
        val existing = message(id = id, status = SwiftStatus.SENT)
        val outbox = slot<OutboxMessage>()
        coEvery { repo.findById(id) } returns existing
        coEvery { repo.saveWithOutbox(any(), capture(outbox)) } answers { firstArg() }

        val result = service.acknowledge(id, "ACK-1")

        assertThat(result.status).isEqualTo(SwiftStatus.ACKNOWLEDGED)
        assertThat(result.ackReceivedAt).isNotNull
        coVerify(exactly = 1) { repo.saveWithOutbox(match { it.status == SwiftStatus.ACKNOWLEDGED }, any()) }
        coVerify(exactly = 0) { repo.save(any()) }
        assertThat(outbox.captured.aggregateId).isEqualTo(id)
        assertThat(outbox.captured.eventType).isEqualTo("swift.message.status-changed")
        val payload = objectMapper.readTree(outbox.captured.payload)
        assertThat(payload.path("status").asText()).isEqualTo("ACKNOWLEDGED")
        assertThat(payload.path("swiftMessageId").asText()).isEqualTo(id.toString())
        assertThat(payload.path("sourceService").asText()).isEqualTo("swift-service")
        assertThat(payload.path("currency").asText()).isEqualTo("EUR")
        assertThat(payload.path("occurredAt").asText()).isEqualTo(result.updatedAt.toString())
        // Contract-safe by construction: the payload keys stay exactly the seven
        // `SwiftMessageEventPayload` declares plus `sourceService`. `ackRef` is NOT one of them --
        // an earlier revision of the AsyncAPI document declared it and the producer never emitted
        // it, so #8718 adds an occurrence of an existing event, not a field.
        assertThat(payload.fieldNames().asSequence().toList())
            .containsExactlyInAnyOrderElementsOf(STATUS_CHANGED_PAYLOAD_KEYS)
    }

    /**
     * #11604: the event `amount` is the Money at the currency's own scale. For EUR the JSON text is
     * byte-identical to main (`10.00`); main shifted JPY and KWD by a fixed two places too.
     */
    @ParameterizedTest(name = "{0} {1} -> amount {2}")
    @CsvSource("1000, EUR, 10.00", "1000, JPY, 1000", "1500, KWD, 1.500", "1500, BHD, 1.500")
    fun `status-changed event amount uses the currency's own minor unit`(
        minorUnits: Long,
        currency: String,
        wire: String,
    ): Unit = runBlocking {
        val id = UUID.randomUUID()
        val outbox = slot<OutboxMessage>()
        coEvery { repo.findById(id) } returns message(id, SwiftStatus.SENT, minorUnits, currency)
        coEvery { repo.saveWithOutbox(any(), capture(outbox)) } answers { firstArg() }

        service.acknowledge(id, "ACK-1")

        assertThat(outbox.captured.payload).contains("\"amount\":$wire,\"currency\":\"$currency\"")
    }

    @Test
    fun `reject sets REJECTED status and publishes the status change`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000012")
        val existing = message(id = id, status = SwiftStatus.SENT)
        val outbox = slot<OutboxMessage>()
        coEvery { repo.findById(id) } returns existing
        coEvery { repo.saveWithOutbox(any(), capture(outbox)) } answers { firstArg() }

        val result = service.reject(id, "invalid details")

        assertThat(result.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(result.rejectionReason).isEqualTo("invalid details")
        coVerify(exactly = 1) {
            repo.saveWithOutbox(
                match {
                    it.status == SwiftStatus.REJECTED &&
                        it.rejectionReason == "invalid details"
                },
                any(),
            )
        }
        coVerify(exactly = 0) { repo.save(any()) }
        assertThat(outbox.captured.eventType).isEqualTo("swift.message.status-changed")
        val payload = objectMapper.readTree(outbox.captured.payload)
        assertThat(payload.path("status").asText()).isEqualTo("REJECTED")
        assertThat(payload.path("swiftMessageId").asText()).isEqualTo(id.toString())
        // `rejectionReason` stays off the wire for the same reason `ackRef` does; it lives on the
        // aggregate, and the event carries the transition.
        assertThat(payload.fieldNames().asSequence().toList())
            .containsExactlyInAnyOrderElementsOf(STATUS_CHANGED_PAYLOAD_KEYS)
    }

    @Test
    fun `send persists a new VALIDATED message when no idempotent match exists`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(any()) } answers { firstArg() }

        val result = service.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 1) { repo.save(match { it.status == SwiftStatus.VALIDATED }) }
    }

    @Test
    fun `getById delegates to the repository`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000020")
        val existing = message(id = id, status = SwiftStatus.VALIDATED)
        coEvery { repo.findById(id) } returns existing

        assertThat(service.getById(id)).isEqualTo(existing)
    }

    @Test
    fun `listAll delegates to the repository`(): Unit = runBlocking {
        val all = listOf(message(id = UUID.randomUUID(), status = SwiftStatus.SENT))
        coEvery { repo.listAllMessages() } returns all

        assertThat(service.listAll()).isEqualTo(all)
    }

    @Test
    fun `listByStatus delegates to the repository`(): Unit = runBlocking {
        val validated = listOf(message(id = UUID.randomUUID(), status = SwiftStatus.VALIDATED))
        coEvery { repo.findByStatus(SwiftStatus.VALIDATED) } returns validated

        assertThat(service.listByStatus(SwiftStatus.VALIDATED)).isEqualTo(validated)
    }

    @Test
    fun `acknowledge throws when the message does not exist`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000099")
        coEvery { repo.findById(id) } returns null

        assertThatThrownBy { runBlocking { service.acknowledge(id, "ACK-1") } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("SWIFT message not found: $id")

        coVerify(exactly = 0) { repo.save(any()) }
        coVerify(exactly = 0) { repo.saveWithOutbox(any(), any()) }
    }

    @Test
    fun `reject throws when the message does not exist`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000098")
        coEvery { repo.findById(id) } returns null

        assertThatThrownBy { runBlocking { service.reject(id, "bad") } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("SWIFT message not found: $id")

        coVerify(exactly = 0) { repo.save(any()) }
        coVerify(exactly = 0) { repo.saveWithOutbox(any(), any()) }
    }

    @Test
    fun `a sanctions HIT on the beneficiary rejects the MT103 before the scheme and opens a CRITICAL case`(): Unit =
        runBlocking {
            coEvery { repo.findByIdempotencyKey("idem-1") } returns null
            coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
            coEvery { screeningPort.screen(any(), ScreeningRole.CREDITOR, any()) } answers {
                ScreeningResult(firstArg(), ScreeningRole.CREDITOR, ScreeningMatchStatus.HIT, 0.97, "LISTED PARTY")
            }
            val case = slot<OpenAmlCaseCommand>()
            coEvery { amlCasePort.openCase(capture(case)) } returns Unit
            coEvery { repo.rejectUndispatched(any(), any()) } answers { firstArg() }

            val result = serviceWithFlag.send(command())

            assertThat(result.status).isEqualTo(SwiftStatus.REJECTED)
            assertThat(result.rejectionReason).isEqualTo(SwiftService.SANCTIONS_REJECTION_REASON)
            coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
            coVerify(exactly = 0) { settlementPort.settle(any()) }
            coVerify(exactly = 1) { repo.rejectUndispatched(match { it.status == SwiftStatus.REJECTED }, any()) }
            coVerify(exactly = 0) { standingPort.debtorStanding(any()) }
            coVerify(exactly = 1) { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) }
            assertThat(case.captured.riskLevel).isEqualTo(AmlCaseSeverity.CRITICAL)
            assertThat(case.captured.matchedEntity).isEqualTo("LISTED PARTY")
        }

    @Test
    fun `a potential hit holds the MT103 in VALIDATED and never reaches the scheme`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
        coEvery { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) } answers {
            ScreeningResult(firstArg(), ScreeningRole.DEBTOR, ScreeningMatchStatus.POTENTIAL_HIT, 0.7, "NEAR MATCH")
        }

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 1) { amlCasePort.openCase(match { it.riskLevel == AmlCaseSeverity.HIGH }) }
    }

    @Test
    fun `a blank ordering customer name holds the MT103 instead of skipping the debtor screen`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
        coEvery { repo.save(any()) } answers { firstArg() }

        val result = serviceWithFlag.send(command(orderingCustomerName = "  "))

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 0) { screeningPort.screen(any(), any(), any()) }
        coVerify(exactly = 1) { amlCasePort.openCase(match { it.alertCode == "PARTY_UNSCREENABLE" }) }
    }

    @Test
    fun `sanctions-service unavailable fails closed - the MT103 stays VALIDATED`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
        coEvery { screeningPort.screen(any(), any(), any()) } throws
            ScreeningUnavailableException(RuntimeException("connection refused"))

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 1) { amlCasePort.openCase(match { it.alertCode == "SCREENING_UNAVAILABLE" }) }
    }

    @Test
    fun `send with flag on advances MT103 to COMPLETED after ACSC and settlement (ADR-0108)`(): Unit = runBlocking {
        val txId = UUID.randomUUID()
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } returns
            SchemeSubmissionOutcome(accepted = true, reasonCode = null, rawMt = "<pacs.008/>")
        coEvery { repo.acceptForBooking(match { it.status == SwiftStatus.SENT }, any()) } answers { firstArg() }
        coEvery { settlementPort.settle(any()) } returns SettlementOutcome(settled = true, transactionId = txId)
        coEvery { repo.completeBooking(match { it.status == SwiftStatus.COMPLETED }, any(), any()) } answers
            { firstArg() }

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.COMPLETED)
        coVerify(exactly = 1) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 1) { settlementPort.settle(any()) }
        coVerify(exactly = 1) { repo.completeBooking(match { it.status == SwiftStatus.COMPLETED }, any(), any()) }
    }

    @Test
    fun `settleAccepted re-settles the stored SENT message without the scheme, keeping its 32A value date`(): Unit =
        runBlocking {
            // The clock is 2024-01-15; the stored 32A date is 2026-05-27. The request must carry the latter.
            val held = message(UUID.randomUUID(), SwiftStatus.SENT)
            val sent = slot<SwiftMessage>()
            coEvery { settlementPort.settle(capture(sent)) } returns SettlementOutcome(true, UUID.randomUUID())
            coEvery { repo.completeBooking(any(), any(), any()) } answers { firstArg() }

            assertThat(serviceWithFlag.settleAccepted(held).message.status).isEqualTo(SwiftStatus.COMPLETED)
            assertThat(sent.captured.valueDate).isEqualTo("20260527")
            assertThat(sent.captured).isEqualTo(held)
            coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        }

    @Test
    fun `settleAccepted never settles a message that is not SENT`(): Unit = runBlocking {
        SwiftStatus.entries.filter { it != SwiftStatus.SENT }.forEach { status ->
            val other = message(UUID.randomUUID(), status)
            assertThat(serviceWithFlag.settleAccepted(other).message).isEqualTo(other)
        }
        coVerify(exactly = 0) { settlementPort.settle(any()) }
    }

    @Test
    fun `a permanent settlement outcome is reported so the re-drive can stop`(): Unit = runBlocking {
        coEvery { settlementPort.settle(any()) } returns SettlementOutcome(false, null, permanent = true)
        val attempt = serviceWithFlag.settleAccepted(message(UUID.randomUUID(), SwiftStatus.SENT))
        assertThat(attempt.permanent).isTrue()
        assertThat(attempt.message.status).isEqualTo(SwiftStatus.SENT)
    }

    @Test
    fun `operator ack and reject stop the re-drive first and are refused while it holds a live claim`(): Unit =
        runBlocking {
            val id = UUID.randomUUID()
            coEvery { repo.findById(id) } returns message(id, SwiftStatus.SENT)
            coEvery { redrive.stop(id, any(), any()) } returns false
            assertThatThrownBy { runBlocking { service.acknowledge(id, "ack") } }
                .isInstanceOf(ResourceConflictException::class.java)
            assertThatThrownBy { runBlocking { service.reject(id, "no") } }
                .isInstanceOf(ResourceConflictException::class.java)
            coVerify(exactly = 0) { repo.saveWithOutbox(any(), any()) }
            coVerify { redrive.stop(id, "operator-ack", any()) }
            coVerify { redrive.stop(id, "operator-reject", any()) }
        }

    @Test
    fun `settlement rethrows cancellation instead of holding the message`(): Unit = runBlocking {
        coEvery { settlementPort.settle(any()) } throws CancellationException("shutdown")
        val held = message(UUID.randomUUID(), SwiftStatus.SENT)
        assertThatThrownBy { runBlocking { serviceWithFlag.settleAccepted(held) } }
            .isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `send with flag on writes sourceService onto both outbox payloads for AuditConsumer attribution`(): Unit =
        runBlocking {
            // #3994/#5256: `sourceService` is the strongest (EVENT-sourced) attribution
            // `AuditConsumer` reads. Before this field, both the SENT and COMPLETED outbox
            // writes fell back to `EventAttribution.TopicAttribution`'s
            // `openbank.payments.swift.event` -> `swift-service` entry — correct, but only
            // TOPIC-sourced. Audit-service subscribes to that topic today, so this is a live
            // attribution upgrade for every SWIFT payment leg, not a forward-looking one.
            val txId = UUID.randomUUID()
            val sentOutbox = slot<OutboxMessage>()
            val completedOutbox = slot<OutboxMessage>()
            coEvery { repo.findByIdempotencyKey("idem-1") } returns null
            coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
            coEvery { schemeGatewayPort.submit(any()) } returns
                SchemeSubmissionOutcome(accepted = true, reasonCode = null, rawMt = "<pacs.008/>")
            coEvery {
                repo.acceptForBooking(match { it.status == SwiftStatus.SENT }, capture(sentOutbox))
            } answers { firstArg() }
            coEvery { settlementPort.settle(any()) } returns SettlementOutcome(settled = true, transactionId = txId)
            coEvery {
                repo.completeBooking(match { it.status == SwiftStatus.COMPLETED }, any(), capture(completedOutbox))
            } answers { firstArg() }

            serviceWithFlag.send(command())

            val sentNode = objectMapper.readTree(sentOutbox.captured.payload)
            val completedNode = objectMapper.readTree(completedOutbox.captured.payload)
            assertThat(sentNode.get("sourceService").asText()).isEqualTo("swift-service")
            assertThat(completedNode.get("sourceService").asText()).isEqualTo("swift-service")
        }

    @Test
    fun `send with flag on holds MT103 in SENT when transaction-service is unavailable`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } returns
            SchemeSubmissionOutcome(accepted = true, reasonCode = null, rawMt = "<pacs.008/>")
        coEvery { repo.acceptForBooking(match { it.status == SwiftStatus.SENT }, any()) } answers { firstArg() }
        coEvery { settlementPort.settle(any()) } throws SettlementUnavailableException("txn-svc down")

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.SENT)
        coVerify(exactly = 0) { repo.completeBooking(match { it.status == SwiftStatus.COMPLETED }, any(), any()) }
    }

    @Test
    fun `settled without transaction identity cannot record booking proof`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(any()) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } returns SchemeSubmissionOutcome(true, null, "<pacs.008/>")
        coEvery { repo.acceptForBooking(any(), any()) } answers { firstArg() }
        coEvery { settlementPort.settle(any()) } returns SettlementOutcome(true, null)
        assertThat(serviceWithFlag.send(command()).status).isEqualTo(SwiftStatus.SENT)
        coVerify(exactly = 0) { repo.completeBooking(any(), any(), any()) }
    }

    @Test
    fun `send with flag on rejects MT103 with mapped reason on scheme reject (RJCT)`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } returns
            SchemeSubmissionOutcome(accepted = false, reasonCode = "AC04", rawMt = "<pacs.002/>")
        coEvery { repo.saveWithOutbox(match { it.status == SwiftStatus.REJECTED }, any()) } answers { firstArg() }

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(result.rejectionReason).contains("AC04")
        coVerify(exactly = 1) { repo.saveWithOutbox(match { it.status == SwiftStatus.REJECTED }, any()) }
        coVerify(exactly = 0) { settlementPort.settle(any()) }
    }

    @Test
    fun `send with flag on holds MT103 in VALIDATED when gateway is unavailable (fail-closed)`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } throws
            SchemeGatewayUnavailableException(RuntimeException("gateway down"))

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 1) { repo.claimSchemeDispatch(any(), any()) }
        coVerify(exactly = 0) { repo.clearSchemeDispatch(any()) }
        coVerify(exactly = 0) {
            repo.saveWithOutbox(
                match { it.status == SwiftStatus.SENT || it.status == SwiftStatus.REJECTED },
                any(),
            )
        }
    }

    @Test
    fun `a scheme call that proved nothing was sent clears the dispatch claim`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } throws
            SchemeGatewayUnavailableException(RuntimeException("connection refused"), requestLeftThisProcess = false)

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 1) { repo.clearSchemeDispatch(any()) }
    }

    @Test
    fun `a message that already carries a dispatch claim is not submitted again`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers { firstArg() }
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
    fun `a failed write after scheme acceptance does not submit the MT103 again`(): Unit = runBlocking {
        val saved = mutableListOf<SwiftMessage>()
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }) } answers {
            firstArg<SwiftMessage>().also { saved += it }
        }
        coEvery { schemeGatewayPort.submit(any()) } returns
            SchemeSubmissionOutcome(accepted = true, reasonCode = null, rawMt = "<pacs.008/>")
        coEvery { repo.acceptForBooking(any(), any()) } throws RuntimeException("write failed")
        coEvery { repo.findById(any()) } answers {
            saved.last().copy(schemeDispatchedAt = Instant.parse("2024-01-15T12:00:00Z"))
        }

        val failed = runCatching { serviceWithFlag.send(command()) }.exceptionOrNull()
        assertThat(failed).isInstanceOf(RuntimeException::class.java)

        val held = saved.last().copy(schemeDispatchedAt = Instant.parse("2024-01-15T12:00:00Z"))
        coEvery { repo.findByIdempotencyKey("idem-1") } returns held
        val replay = serviceWithFlag.send(command())

        assertThat(replay.schemeDispatchedAt).isNotNull()
        coVerify(exactly = 1) { schemeGatewayPort.submit(any()) }
    }

    @Test
    fun `send with flag on is a no-op for non-MT103 message types`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(any()) } answers { firstArg() }

        val result = serviceWithFlag.send(command(messageType = SwiftMessageType.MT202))

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 0) { settlementPort.settle(any()) }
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
    fun `exhausted retries reject with the same text as a refusal`(): Unit = runBlocking {
        coEvery { standingPort.debtorStanding(any()) } returns DebtorStanding.UNAVAILABLE
        coEvery { standingRetry.defer(any(), any(), any()) } returns RescheduleOutcome(6, null, exhausted = true)
        coEvery { repo.rejectUndispatched(any(), any()) } answers { firstArg() }

        val result = serviceWithFlag.release(message(UUID.randomUUID(), SwiftStatus.VALIDATED))

        assertThat(result.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(result.rejectionReason).isEqualTo("PAYMENT_NOT_EXECUTED")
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
        coVerify(exactly = 0) { repo.save(any()) }
        assertNothingSent()
    }

    @Test
    fun `a message screening holds leaves the retry schedule`(): Unit = runBlocking {
        coEvery { screeningPort.screen(any(), any(), any()) } throws
            ScreeningUnavailableException(RuntimeException("down"))
        val held = message(UUID.randomUUID(), SwiftStatus.VALIDATED)
        assertThat(serviceWithFlag.release(held)).isEqualTo(held)
        coVerify(exactly = 1) { standingRetry.cancel(held.id) }
        assertNothingSent()
    }

    /** Everything after the debtor check would succeed, so only that check can stop the message. */
    private fun accepted() {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(any()) } answers { firstArg() }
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

    private fun command(
        senderBic: String = "ABCDEFGH",
        receiverBic: String = "IJKLMNOP",
        messageType: SwiftMessageType = SwiftMessageType.MT103,
        valueDate: String = "20260527",
        orderingCustomerName: String? = "Alice",
    ) = SendSwiftCommand(
        idempotencyKey = "idem-1",
        messageType = messageType,
        senderBic = senderBic,
        receiverBic = receiverBic,
        transactionReference = "TRX-001",
        relatedReference = null,
        valueDate = valueDate,
        amount = SwiftMessage.moneyOfMinorUnits(1000, "EUR"),
        orderingCustomerAccount = "DE89370400440532013000",
        orderingCustomerAccountId = ACCOUNT_ID,
        orderingCustomerName = orderingCustomerName,
        beneficiaryAccount = "GB33BUKB20201555555555",
        beneficiaryName = "Bob",
        remittanceInfo = "Invoice 1",
        chargeCode = "SHA",
        priority = SwiftPriority.NORMAL,
    )

    private companion object {
        val ACCOUNT_ID: UUID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")

        /**
         * The whole wire surface of `swift.message.status-changed` — the seven keys
         * `docs/asyncapi/openbank-events.yaml` declares plus `sourceService`. Asserting the key
         * SET, not just the values, is what makes "#8718 adds no field" a claim the test can fail.
         */
        val STATUS_CHANGED_PAYLOAD_KEYS = listOf(
            "sourceService",
            "swiftMessageId",
            "paymentSagaRef",
            "status",
            "messageType",
            "amount",
            "currency",
            "occurredAt",
        )
    }

    private fun message(id: UUID, status: SwiftStatus, minorUnits: Long = 1000, currency: String = "EUR") =
        SwiftMessage(
            id = id,
            idempotencyKey = "idem-1",
            messageType = SwiftMessageType.MT103,
            senderBic = "ABCDEFGH",
            receiverBic = "IJKLMNOP",
            transactionReference = "TRX-001",
            relatedReference = null,
            valueDate = "20260527",
            amount = SwiftMessage.moneyOfMinorUnits(minorUnits, currency),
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
}
