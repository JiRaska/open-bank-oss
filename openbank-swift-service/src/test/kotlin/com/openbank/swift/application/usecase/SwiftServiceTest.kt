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
import com.openbank.swift.application.port.out.AmlCasePort
import com.openbank.swift.application.port.out.ListMatch
import com.openbank.swift.application.port.out.OpenAmlCaseCommand
import com.openbank.swift.application.port.out.SanctionsScreeningPort
import com.openbank.swift.application.port.out.SchemeGatewayPort
import com.openbank.swift.application.port.out.SchemeGatewayUnavailableException
import com.openbank.swift.application.port.out.SchemeMessageInvalidException
import com.openbank.swift.application.port.out.SchemeSubmissionOutcome
import com.openbank.swift.application.port.out.ScreenedName
import com.openbank.swift.application.port.out.ScreeningUnavailableException
import com.openbank.swift.application.port.out.SettlementOutcome
import com.openbank.swift.application.port.out.SettlementPort
import com.openbank.swift.application.port.out.SettlementUnavailableException
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.application.port.out.SwiftSettlementRedrivePort
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftMessageType
import com.openbank.swift.domain.model.SwiftPriority
import com.openbank.swift.domain.model.SwiftStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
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
import org.junit.jupiter.params.provider.EnumSource
import java.time.Clock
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
            ScreenedName(
                ScreeningResult(firstArg(), secondArg(), ScreeningMatchStatus.CLEAR, 0.0, null),
                truncated = false,
            )
        }
    }
    private val amlCasePort = mockk<AmlCasePort>().also { coEvery { it.openCase(any()) } returns Unit }
    private val clock = Clock.fixed(Instant.parse("2024-01-15T12:00:00Z"), ZoneOffset.UTC)
    private val screeningCases = InMemoryScreeningCases()
    private val screening = SwiftSanctionsScreening(
        screeningPort,
        SwiftScreeningCases(screeningCases, amlCasePort, repo, objectMapper, clock),
    )
    private val standing = mockk<SwiftDebtorStanding>(relaxed = true).also {
        coEvery { it.stop(any()) } returns null
        every { it.leaseUntil(any()) } returns LEASE_END
    }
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
        coEvery { repo.findById(any()) } returns null
    }

    @Test
    fun `send is idempotent`(): Unit = runBlocking {
        val existing =
            message(id = UUID.fromString("00000000-0000-0000-0000-000000000010"), status = SwiftStatus.VALIDATED)
        coEvery { repo.findByIdempotencyKey("idem-1") } returns existing

        val result = service.send(command())

        assertThat(result).isEqualTo(existing)
        coVerify(exactly = 0) { repo.save(any(), any()) }
    }

    @Test
    fun `send validates and throws IllegalArgumentException on invalid BIC`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null

        assertThatThrownBy { runBlocking { service.send(command(senderBic = "ABC123")) } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("SWIFT validation failed")
            .hasMessageContaining("Invalid sender BIC: ABC123")

        coVerify(exactly = 0) { repo.save(any(), any()) }
    }

    @Test
    fun `send rejects YYYY-MM-DD valueDate format with IllegalArgumentException`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null

        assertThatThrownBy { runBlocking { service.send(command(valueDate = "2026-05-27")) } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("SWIFT validation failed")
            .hasMessageContaining("Invalid valueDate '2026-05-27': must be YYYYMMDD")

        coVerify(exactly = 0) { repo.save(any(), any()) }
    }

    @Test
    fun `acknowledge transitions to ACKNOWLEDGED and publishes the status change`(): Unit = runBlocking {
        // #8718: the transition used to go through the plain `save`, so nothing downstream --
        // audit-service included -- ever learned an operator had acknowledged. `decideByOperator`
        // is the atomic form: no state change without its event, no event without the change.
        val id = UUID.fromString("00000000-0000-0000-0000-000000000011")
        val existing = message(id = id, status = SwiftStatus.SENT)
        val outbox = slot<OutboxMessage>()
        coEvery { repo.findById(id) } returns existing
        coEvery { repo.decideByOperator(any(), SwiftStatus.SENT, capture(outbox)) } answers { firstArg() }

        val result = service.acknowledge(id, "ACK-1")

        assertThat(result.status).isEqualTo(SwiftStatus.ACKNOWLEDGED)
        assertThat(result.ackReceivedAt).isNotNull
        coVerify(exactly = 1) { repo.decideByOperator(match { it.status == SwiftStatus.ACKNOWLEDGED }, any(), any()) }
        coVerify(exactly = 0) { repo.save(any(), any()) }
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
        coEvery { repo.decideByOperator(any(), SwiftStatus.SENT, capture(outbox)) } answers { firstArg() }

        service.acknowledge(id, "ACK-1")

        assertThat(outbox.captured.payload).contains("\"amount\":$wire,\"currency\":\"$currency\"")
    }

    @Test
    fun `reject sets REJECTED status and publishes the status change`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000012")
        val existing = message(id = id, status = SwiftStatus.SENT)
        val outbox = slot<OutboxMessage>()
        coEvery { repo.findById(id) } returns existing
        coEvery { repo.decideByOperator(any(), SwiftStatus.SENT, capture(outbox)) } answers { firstArg() }

        val result = service.reject(id, "invalid details")

        assertThat(result.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(result.rejectionReason).isEqualTo("invalid details")
        coVerify(exactly = 1) {
            repo.decideByOperator(
                match {
                    it.status == SwiftStatus.REJECTED &&
                        it.rejectionReason == "invalid details"
                },
                any(),
                any(),
            )
        }
        coVerify(exactly = 0) { repo.save(any(), any()) }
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
        coEvery { repo.save(any(), any()) } answers { firstArg() }

        val result = service.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 1) { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) }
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

        coVerify(exactly = 0) { repo.save(any(), any()) }
        coVerify(exactly = 0) { repo.decideByOperator(any(), any(), any()) }
    }

    @Test
    fun `reject throws when the message does not exist`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000098")
        coEvery { repo.findById(id) } returns null

        assertThatThrownBy { runBlocking { service.reject(id, "bad") } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("SWIFT message not found: $id")

        coVerify(exactly = 0) { repo.save(any(), any()) }
        coVerify(exactly = 0) { repo.decideByOperator(any(), any(), any()) }
    }

    @Test
    fun `a sanctions HIT on the beneficiary rejects the MT103 before the scheme and opens a CRITICAL case`(): Unit =
        runBlocking {
            coEvery { repo.findByIdempotencyKey("idem-1") } returns null
            coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
            coEvery { screeningPort.screen(any(), ScreeningRole.CREDITOR, any()) } answers {
                ScreenedName(
                    ScreeningResult(firstArg(), ScreeningRole.CREDITOR, ScreeningMatchStatus.HIT, 0.97, "LISTED PARTY"),
                    listOf(ListMatch("EU", "7", "LISTED PARTY", 0.97)),
                )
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
            coVerify(exactly = 0) { standing.stop(any()) }
            coVerify(exactly = 1) { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) }
            assertThat(case.captured.riskLevel).isEqualTo(AmlCaseSeverity.CRITICAL)
            assertThat(case.captured.matchedEntity).isEqualTo("LISTED PARTY")
        }

    @Test
    fun `a potential hit holds the MT103 in VALIDATED and never reaches the scheme`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
        coEvery { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) } answers {
            ScreenedName(
                ScreeningResult(
                    firstArg(),
                    ScreeningRole.DEBTOR,
                    ScreeningMatchStatus.POTENTIAL_HIT,
                    0.7,
                    "NEAR MATCH",
                ),
                listOf(ListMatch("EU", "8", "NEAR MATCH", 0.7)),
            )
        }

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        assertHeld("SANCTIONS_HIT")
    }

    @Test
    fun `a blank ordering customer name holds the MT103 instead of skipping the debtor screen`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
        coEvery { repo.save(any(), any()) } answers { firstArg() }

        val result = serviceWithFlag.send(command(orderingCustomerName = "  "))

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 0) { screeningPort.screen(any(), any(), any()) }
        assertHeld("PARTY_UNSCREENABLE")
    }

    @Test
    fun `sanctions-service unavailable fails closed - the MT103 stays VALIDATED`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
        coEvery { screeningPort.screen(any(), any(), any()) } throws
            ScreeningUnavailableException(RuntimeException("connection refused"))

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        assertHeld("SCREENING_UNAVAILABLE")
    }

    /** A hold asks for its case with an event. It never opens one that a single person could decide. */
    private fun assertHeld(alertCode: String) {
        assertThat(screeningCases.stored.values.single().alertCode).isEqualTo(alertCode)
        assertThat(screeningCases.heldEvents.single().payload).contains("PAYMENT_HELD", alertCode)
        coVerify(exactly = 0) { amlCasePort.openCase(any()) }
    }

    @Test
    fun `send with flag on advances MT103 to COMPLETED after ACSC and settlement (ADR-0108)`(): Unit = runBlocking {
        val txId = UUID.randomUUID()
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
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
            coVerify(exactly = 0) { repo.decideByOperator(any(), any(), any()) }
            coVerify { redrive.stop(id, "operator-ack", any()) }
            coVerify { redrive.stop(id, "operator-reject", any()) }
        }

    @Test
    fun `an unsent message is never acknowledged, and a refused rejection stops no settlement re-drive`(): Unit =
        runBlocking {
            val id = UUID.randomUUID()
            coEvery { repo.findById(id) } returns message(id, SwiftStatus.VALIDATED)
            coEvery { repo.decideByOperator(any(), SwiftStatus.VALIDATED, any()) } throws
                ResourceConflictException("may already have been sent")
            assertThatThrownBy { runBlocking { service.acknowledge(id, "ack") } }
                .isInstanceOf(ResourceConflictException::class.java)
            assertThatThrownBy { runBlocking { service.reject(id, "no") } }
                .isInstanceOf(ResourceConflictException::class.java)
            coVerify(exactly = 1) { repo.decideByOperator(match { it.status == SwiftStatus.REJECTED }, any(), any()) }
            coVerify(exactly = 0) { repo.decideByOperator(match { it.status != SwiftStatus.REJECTED }, any(), any()) }
            coVerify(exactly = 0) { redrive.stop(any(), any(), any()) }
            coVerify(exactly = 0) { repo.saveWithOutbox(any(), any()) }
        }

    @ParameterizedTest
    @EnumSource(SwiftStatus::class, names = ["VALIDATED", "SENT"], mode = EnumSource.Mode.EXCLUDE)
    fun `a message that already has its result can be neither acknowledged nor rejected`(status: SwiftStatus): Unit =
        runBlocking {
            val id = UUID.randomUUID()
            coEvery { repo.findById(id) } returns message(id, status)
            assertThatThrownBy { runBlocking { service.acknowledge(id, "ack") } }
                .isInstanceOf(ResourceConflictException::class.java)
            assertThatThrownBy { runBlocking { service.reject(id, "no") } }
                .isInstanceOf(ResourceConflictException::class.java)
            coVerify(exactly = 0) { redrive.stop(any(), any(), any()) }
            coVerify(exactly = 0) { repo.decideByOperator(any(), any(), any()) }
        }

    @Test
    fun `a message that cannot be built is rejected at once with its own reason`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(any(), any()) } answers { firstArg() }
        coEvery { repo.saveWithOutbox(any(), any(), any()) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } answers {
            throw SchemeMessageInvalidException(firstArg<SwiftMessage>().id, IllegalStateException("not valid"))
        }

        val result = serviceWithFlag.send(command().copy(customerPartyId = UUID.randomUUID()))

        assertThat(result.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(result.rejectionReason).isEqualTo("MESSAGE_NOT_VALID")
        coVerify(exactly = 1) {
            repo.saveWithOutbox(any(), any(), match { it.eventType == CUSTOMER_NOTICE_EVENT_TYPE })
        }
        coVerify(exactly = 0) { standing.reopen(any()) }
    }

    @Test
    fun `an MT103 is stored with its retry time only when it is going to be released`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(any(), any()) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } throws
            SchemeGatewayUnavailableException(RuntimeException("down"), requestLeftThisProcess = false)

        service.send(command())
        coVerify(exactly = 1) { repo.save(any(), null) }
        serviceWithFlag.send(command())
        coVerify(exactly = 1) { repo.save(any(), LEASE_END) }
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
            coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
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
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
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
        coEvery { repo.save(any(), any()) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } returns SchemeSubmissionOutcome(true, null, "<pacs.008/>")
        coEvery { repo.acceptForBooking(any(), any()) } answers { firstArg() }
        coEvery { settlementPort.settle(any()) } returns SettlementOutcome(true, null)
        assertThat(serviceWithFlag.send(command()).status).isEqualTo(SwiftStatus.SENT)
        coVerify(exactly = 0) { repo.completeBooking(any(), any(), any()) }
    }

    @Test
    fun `send with flag on rejects MT103 with mapped reason on scheme reject (RJCT)`(): Unit = runBlocking {
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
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
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers { firstArg() }
        coEvery { schemeGatewayPort.submit(any()) } throws
            SchemeGatewayUnavailableException(RuntimeException("gateway down"))

        val result = serviceWithFlag.send(command())

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
        coVerify(exactly = 1) { repo.claimSchemeDispatch(any(), any()) }
        coVerify(exactly = 0) { standing.reopen(any()) }
        coVerify(exactly = 0) {
            repo.saveWithOutbox(
                match { it.status == SwiftStatus.SENT || it.status == SwiftStatus.REJECTED },
                any(),
            )
        }
    }

    @Test
    fun `a failed write after scheme acceptance does not submit the MT103 again`(): Unit = runBlocking {
        val saved = mutableListOf<SwiftMessage>()
        coEvery { repo.findByIdempotencyKey("idem-1") } returns null
        coEvery { repo.save(match { it.status == SwiftStatus.VALIDATED }, any()) } answers {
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
        coEvery { repo.save(any(), any()) } answers { firstArg() }

        val result = serviceWithFlag.send(command(messageType = SwiftMessageType.MT202))

        assertThat(result.status).isEqualTo(SwiftStatus.VALIDATED)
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
        val LEASE_END: Instant = Instant.parse("2024-01-15T12:05:00Z")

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
