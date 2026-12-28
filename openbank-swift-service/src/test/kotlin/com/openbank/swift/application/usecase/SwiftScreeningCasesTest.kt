// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.swift.application.port.out.AmlCasePort
import com.openbank.swift.application.port.out.OpenAmlCaseCommand
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.domain.model.ScreeningCase
import com.openbank.swift.domain.model.ScreeningCaseVerdict
import com.openbank.swift.domain.model.ScreeningDecisionOutcome
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftMessageType
import com.openbank.swift.domain.model.SwiftPriority
import com.openbank.swift.domain.model.SwiftStatus
import com.openbank.swift.infrastructure.client.SanctionsScreeningAdapter
import com.openbank.swift.infrastructure.client.SanctionsServiceClient
import com.openbank.swift.infrastructure.client.ScreenMatch
import com.openbank.swift.infrastructure.client.ScreenRequest
import com.openbank.swift.infrastructure.client.ScreenResponse
import com.openbank.swift.infrastructure.kafka.ScreeningDecisionConsumer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** #15724: a hold is recorded with its case, the case is opened for certain, and only its decision ends it. */
class SwiftScreeningCasesTest {
    private val now = Instant.parse("2026-05-27T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }
    private val store = InMemoryScreeningCases()
    private val sentCases = mutableListOf<OpenAmlCaseCommand>()
    private var amlDown = false
    private val aml = object : AmlCasePort {
        override suspend fun openCase(command: OpenAmlCaseCommand) {
            sentCases += command
            check(!amlDown) { "aml-service is down" }
        }
    }
    private val repo = mockk<SwiftRepository>()
    private val cases = SwiftScreeningCases(store, aml, repo, mapper, clock)
    private var creditorHits = listOf(match("LISTED ONE", 0.7))
    private var creditorStatus = "POTENTIAL_HIT"
    private var debtorHits = emptyList<ScreenMatch>()
    private var creditorTruncated: Boolean? = false
    private var debtorTruncated: Boolean? = false
    private val client = object : SanctionsServiceClient {
        override fun screen(request: ScreenRequest): Uni<ScreenResponse> {
            val creditor = request.name == message.beneficiaryName
            val hits = if (creditor) creditorHits else debtorHits
            val status = when {
                creditor -> creditorStatus
                debtorHits.isEmpty() -> "CLEAR"
                else -> "POTENTIAL_HIT"
            }
            val truncated = if (creditor) creditorTruncated else debtorTruncated
            val score = hits.maxOfOrNull { it.matchScore ?: 0.0 }
            return Uni.createFrom().item(ScreenResponse(status, score, hits, truncated))
        }
    }

    /** The real adapter, so that what it leaves out is missing here too. */
    private val screening = SwiftSanctionsScreening(SanctionsScreeningAdapter(client).also { it.self = it }, cases)
    private val consumer = ScreeningDecisionConsumer(mapper, cases)
    private val message = message()

    @Test
    fun `the case of a rejection that could not be opened is tried again under the same key`(): Unit = runBlocking {
        amlDown = true
        creditorStatus = "HIT"
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.REJECT)
        val held = store.stored.values.single()
        assertThat(store.nextAt[held.id]).isEqualTo(now.plus(Duration.ofMinutes(1)))

        amlDown = false
        coEvery { repo.findById(message.id) } returns message
        store.nextAt[held.id] = now
        assertThat(cases.openPending(10)).isEqualTo(1)
        assertThat(store.opened).containsExactly(held.id)
        assertThat(sentCases.map { it.idempotencyKey }.distinct()).containsExactly(held.caseKey)
        assertThat(cases.openPending(10)).isZero()
    }

    @Test
    fun `a cleared finding lets the message go on, a new or stronger one does not`(): Unit = runBlocking {
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
        cases.decide(store.stored.values.single().caseKey, ScreeningDecisionOutcome.CLEARED)
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.RELEASE)

        creditorHits = listOf(match("LISTED TWO", 0.7))
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
        creditorHits = listOf(match("LISTED ONE", 1.0))
        creditorStatus = "HIT"
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.REJECT)
    }

    @Test
    fun `the case shows every list entry of both names`(): Unit = runBlocking {
        debtorHits = listOf(match("OTHER", 0.6, "EU", "77"))
        creditorHits = listOf(match("LISTED ONE", 0.7, "OFAC", "11"), match("LISTED\nTWO", 0.65, "UN", null))
        screening.screen(message)
        assertThat(evidence().filterKeys { it.startsWith("finding_") }.values).containsExactly(
            "DEBTOR POTENTIAL_HIT: list EU, entry 77, name OTHER, score 0.6",
            "CREDITOR POTENTIAL_HIT: list OFAC, entry 11, name LISTED ONE, score 0.7",
            "CREDITOR POTENTIAL_HIT: list UN, entry not named, name LISTED TWO, score 0.65",
        )
        assertThat(evidence()["sanctions_matched_entity"]).isEqualTo("OTHER; LISTED ONE; LISTED TWO")
    }

    /** The first entry stays the same, so an adapter that drops the others would let each of these go on. */
    @Test
    fun `clearing a case that showed fewer entries, or a changed one, keeps the message held`(): Unit = runBlocking {
        val first = match("LISTED ONE", 0.7, "OFAC", "11")
        val second = match("LISTED TWO", 0.65, "UN", "22")
        listOf(
            listOf(first) to listOf(first, second),
            listOf(first, second) to listOf(first, second.copy(matchScore = 0.68)),
            listOf(first, second) to listOf(first, second.copy(matchedId = "23")),
            listOf(first, second) to listOf(first, second.copy(listType = "EU")),
            listOf(first, second) to listOf(first, second.copy(matchedName = "LISTED THREE")),
        ).forEach { (shown, later) ->
            store.stored.clear()
            creditorHits = shown
            assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
            cases.decide(store.stored.values.single().caseKey, ScreeningDecisionOutcome.CLEARED)
            assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.RELEASE)

            creditorHits = later
            assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
            // Back to what was cleared before: the later hold is still undecided.
            creditorHits = shown
            assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
        }
    }

    @Test
    fun `clearing the older of two open holds does not release what only the newer one shows`(): Unit = runBlocking {
        screening.screen(message)
        val first = store.stored.values.single()
        debtorHits = listOf(match("OTHER", 0.6))
        screening.screen(message)
        val both = store.stored.values.last()

        cases.decide(first.caseKey, ScreeningDecisionOutcome.CLEARED)
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
        assertThat(store.stored).hasSize(2)

        cases.decide(both.caseKey, ScreeningDecisionOutcome.CLEARED)
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.RELEASE)
    }

    @Test
    fun `a match of either name is never cleared unless the service says it is complete`(): Unit = runBlocking {
        for (count in COUNTS) {
            for (creditorSilent in listOf(true, false)) {
                store.stored.clear()
                creditorHits = if (creditorSilent) entries(count) else listOf(match("LISTED ONE", 0.7))
                debtorHits = if (creditorSilent) emptyList() else entries(count)
                creditorTruncated = if (creditorSilent) null else false
                debtorTruncated = if (creditorSilent) false else null
                assertThat(clearAndScreenAgain()).describedAs("$count entries").isEqualTo(SwiftScreeningVerdict.HOLD)
                assertThat(evidence()["finding_1"])
                    .contains("cannot release the message", "not confirmed as complete", "have to be screened again")
            }
        }
    }

    @Test
    fun `a hold that nobody could clear is released once a new screening is complete and cleared`(): Unit =
        runBlocking {
            creditorTruncated = null
            assertThat(clearAndScreenAgain()).isEqualTo(SwiftScreeningVerdict.HOLD)

            // The service now states the field. The same entry needs a decision of its own.
            creditorTruncated = false
            cases.decide(store.stored.values.last().caseKey, ScreeningDecisionOutcome.CLEARED)
            assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
            assertThat(evidence().values).noneMatch { it.contains("cannot release") }
            cases.decide(store.stored.values.last().caseKey, ScreeningDecisionOutcome.CLEARED)
            assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.RELEASE)
        }

    @Test
    fun `a match that is not stated to be complete can always be rejected`(): Unit = runBlocking {
        creditorTruncated = null
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
        coEvery { repo.findById(message.id) } returns message
        coEvery { repo.rejectUndispatched(any(), any(), any()) } answers { firstArg() }
        cases.decide(store.stored.values.single().caseKey, ScreeningDecisionOutcome.BLOCKED)
        coVerify(exactly = 1) { repo.rejectUndispatched(match { it.status == SwiftStatus.REJECTED }, any(), any()) }
    }

    @Test
    fun `an unfinished screening of either name holds the message whatever its status, and is never cleared`(): Unit =
        runBlocking {
            for (status in listOf("CLEAR", "WHITELISTED", "POTENTIAL_HIT")) {
                for (creditorCut in listOf(true, false)) {
                    store.stored.clear()
                    creditorStatus = status
                    creditorHits = if (status == "CLEAR") emptyList() else listOf(match("LISTED ONE", 0.7))
                    creditorTruncated = creditorCut
                    debtorTruncated = !creditorCut
                    assertThat(clearAndScreenAgain()).isEqualTo(SwiftScreeningVerdict.HOLD)
                    assertThat(evidence()["finding_1"]).contains("cannot release", "not confirmed as complete")
                }
            }
            creditorStatus = "HIT"
            assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.REJECT)
        }

    @Test
    fun `a complete list is cleared whatever its length, and nothing found on it releases`(): Unit = runBlocking {
        for (count in COUNTS + (COUNTS.last() + 1)) {
            store.stored.clear()
            creditorHits = entries(count)
            assertThat(clearAndScreenAgain()).describedAs("$count entries").isEqualTo(SwiftScreeningVerdict.RELEASE)
        }

        store.stored.clear()
        creditorHits = emptyList()
        creditorStatus = "CLEAR"
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.RELEASE)
        assertThat(store.stored).isEmpty()
    }

    @Test
    fun `the completeness flag is read as it was sent`() {
        fun read(json: String) = mapper.readValue(json, ScreenResponse::class.java).truncated
        assertThat(read("""{"status":"CLEAR"}""")).isNull()
        assertThat(read("""{"status":"CLEAR","truncated":false}""")).isFalse()
        assertThat(read("""{"status":"CLEAR","truncated":true}""")).isTrue()
    }

    @Test
    fun `a list too long to show is never cleared`(): Unit = runBlocking {
        val length = SwiftSanctionsScreening.MAX_SHOWN / 2
        creditorHits = (1..2).map { match("N".repeat(length), 0.7, entry = "$it") }
        assertThat(clearAndScreenAgain()).isEqualTo(SwiftScreeningVerdict.HOLD)
        assertThat(evidence()["finding_1"]).contains("too long")
    }

    private fun entries(count: Int) = (1..count).map { match("LISTED $it", 0.7, entry = "$it") }

    private suspend fun clearAndScreenAgain(): SwiftScreeningVerdict {
        assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
        cases.decide(store.stored.values.single().caseKey, ScreeningDecisionOutcome.CLEARED)
        return screening.screen(message)
    }

    @Test
    fun `a hold asks for a case that two people decide, and opens none itself`(): Unit = runBlocking {
        screening.screen(message)
        screening.screen(message)
        assertThat(sentCases).isEmpty()
        val event = mapper.readTree(store.heldEvents.single().payload)
        val fields = listOf(
            "eventType",
            "rail",
            "paymentId",
            "caseKey",
            "debtorAccountId",
            "customerReference",
            "initiatedBy",
            "initiatorPersonId",
        )
        assertThat(fields.map { event.path(it).asText() }).containsExactly(
            "PAYMENT_HELD",
            "SWIFT",
            message.id.toString(),
            "payment-hold:swift:${message.id}",
            message.orderingCustomerAccountId.toString(),
            "TRX-CASE",
            "carl",
            "person-carl",
        )
        assertThat(event.path("review").asInt()).isEqualTo(1)
        assertThat(store.heldEvents.single().payload).doesNotContain(
            message.beneficiaryName,
            message.orderingCustomerName,
            message.beneficiaryAccount,
        )

        // A further finding is a further review with a key of its own.
        creditorHits = listOf(match("LISTED TWO", 0.7))
        screening.screen(message)
        val second = mapper.readTree(store.heldEvents.last().payload)
        assertThat(second.path("caseKey").asText()).isEqualTo("payment-hold:swift:${message.id}:2")
        assertThat(second.path("review").asInt()).isEqualTo(2)
    }

    @Test
    fun `a hold is asked for again with the same event until its case is reported`(): Unit = runBlocking {
        screening.screen(message)
        val held = store.stored.values.single()
        assertThat(cases.openPending(10)).isZero()
        assertThat(store.heldEvents).hasSize(1)

        store.nextAt[held.id] = now
        assertThat(cases.openPending(10)).isZero()
        assertThat(store.heldEvents).hasSize(2)
        assertThat(store.heldEvents.map { it.payload }.distinct()).hasSize(1)
        assertThat(store.heldEvents.map { it.eventId }.distinct()).hasSize(2)
        assertThat(store.nextAt[held.id]).isEqualTo(now.plus(Duration.ofMinutes(10)))
        assertThat(sentCases).isEmpty()

        // A case that the intake did not open is not the case of the hold.
        store.nextAt[held.id] = now
        consumer.consume(created(held.caseKey, origin = null))
        cases.openPending(10)
        assertThat(store.heldEvents).hasSize(3)

        store.nextAt[held.id] = now
        consumer.consume(created(held.caseKey))
        cases.openPending(10)
        assertThat(store.heldEvents).hasSize(3)
        assertThat(store.stored[held.id]?.heldEvent).isNull()
        assertThat(store.stored[held.id]?.decision).isNull()
    }

    @Test
    fun `one hold that cannot be asked for again does not stop the others and leaves the front`(): Unit = runBlocking {
        screening.screen(message)
        val broken = store.stored.values.single()
        screening.screen(message.copy(id = UUID.randomUUID()))
        val healthy = store.stored.values.last()
        store.failing += broken.id
        listOf(broken, healthy).forEach { store.nextAt[it.id] = now }

        cases.openPending(10)

        assertThat(store.heldEvents).hasSize(3)
        assertThat(store.heldEvents.last().aggregateId).isEqualTo(healthy.messageId)
        assertThat(store.nextAt[broken.id]).isAfter(now)
    }

    @Test
    fun `a decision also shows that the case exists`(): Unit = runBlocking {
        screening.screen(message)
        val held = store.stored.values.single()
        consumer.consume(event(held.caseKey, "UNDER_REVIEW"))
        assertThat(store.opened).containsExactly(held.id)
        consumer.consume(event(held.caseKey, "CLEARED"))
        assertThat(store.stored[held.id]?.decision).isEqualTo(ScreeningDecisionOutcome.CLEARED)
    }

    @Test
    fun `a decision of a case that the hold intake did not open decides nothing`(): Unit = runBlocking {
        screening.screen(message)
        val held = store.stored.values.single()
        listOf(null, "REST", "").forEach { consumer.consume(event(held.caseKey, "CLEARED", origin = it)) }
        assertThat(store.stored[held.id]?.decision).isNull()
        consumer.consume(event(held.caseKey, "CLEARED"))
        assertThat(store.stored[held.id]?.decision).isEqualTo(ScreeningDecisionOutcome.CLEARED)
    }

    @Test
    fun `a clearance is valid for its own message only`(): Unit = runBlocking {
        screening.screen(message)
        cases.decide(store.stored.values.single().caseKey, ScreeningDecisionOutcome.CLEARED)
        assertThat(screening.screen(message.copy(id = UUID.randomUUID()))).isEqualTo(SwiftScreeningVerdict.HOLD)
    }

    @Test
    fun `a hit that names nobody can never be cleared`(): Unit = runBlocking {
        listOf(emptyList(), listOf(match(null, 0.7)), listOf(match("LISTED ONE", 0.7), match(" ", 0.6))).forEach {
            store.stored.clear()
            creditorHits = it
            screening.screen(message)
            cases.decide(store.stored.values.single().caseKey, ScreeningDecisionOutcome.CLEARED)
            assertThat(screening.screen(message)).isEqualTo(SwiftScreeningVerdict.HOLD)
        }
    }

    @Test
    fun `BLOCKED rejects the held message unsent`(): Unit = runBlocking {
        screening.screen(message)
        val held = store.stored.values.single()
        coEvery { repo.findById(message.id) } returns message
        coEvery { repo.rejectUndispatched(any(), any()) } answers { firstArg() }
        consumer.consume(event(held.caseKey, "BLOCKED"))
        coVerify(exactly = 1) {
            repo.rejectUndispatched(
                match { it.id == message.id && it.status == SwiftStatus.REJECTED },
                any(),
                notice = null,
            )
        }
        assertThat(store.stored[held.id]?.decision).isEqualTo(ScreeningDecisionOutcome.BLOCKED)
        // A later decision changes nothing.
        consumer.consume(event(held.caseKey, "CLEARED"))
        assertThat(store.stored[held.id]?.decision).isEqualTo(ScreeningDecisionOutcome.BLOCKED)
    }

    @ParameterizedTest
    @ValueSource(strings = ["ESCALATED", "UNDER_REVIEW", ""])
    fun `any other status keeps the message held`(status: String): Unit = runBlocking {
        screening.screen(message)
        val held = store.stored.values.single()
        consumer.consume(event(held.caseKey, status))
        assertThat(store.stored[held.id]?.decision).isNull()
    }

    @Test
    fun `a decision under any other key decides nothing`(): Unit = runBlocking {
        screening.screen(message)
        val held = store.stored.values.single()
        listOf(
            "aml-swift-${message.id}:${held.id}",
            "payment-hold:swift:${UUID.randomUUID()}",
            "payment-hold:domestic:${message.id}",
            "${held.caseKey}:1",
            "${held.caseKey}:2",
            "${held.caseKey}:+1",
            "${held.caseKey}:1:1",
            "payment-hold:swift:",
            "",
        ).forEach { consumer.consume(event(it, "CLEARED")) }
        assertThat(store.stored[held.id]?.decision).isNull()
    }

    @Test
    fun `the key of a hold names the message and its number and nothing else`() {
        val hold = ScreeningCase(
            UUID.randomUUID(), message.id, ScreeningCaseVerdict.HOLD,
            "SANCTIONS_HIT", AmlCaseSeverity.HIGH, null, null, emptySet(), now, review = 1,
        )
        listOf(1, 2, 17).forEach {
            assertThat(ScreeningCase.parseHoldKey(hold.copy(review = it).caseKey)).isEqualTo(message.id to it)
        }
    }

    private fun evidence(): Map<String, String> = mapper.readTree(store.heldEvents.last().payload)
        .path("steps").path(0).path("evidence").properties().associate { (key, value) -> key to value.asText() }

    /** The creation event of a case names its status `status`, not `newStatus`. */
    private fun created(caseKey: String, origin: String? = "PAYMENT_HOLD_INTAKE") = mapper.writeValueAsString(
        mapOf("status" to "UNDER_REVIEW", "idempotencyKey" to caseKey) +
            listOfNotNull(origin?.let { "origin" to it }),
    )

    private fun event(caseKey: String, status: String, origin: String? = "PAYMENT_HOLD_INTAKE") =
        mapper.writeValueAsString(
            mapOf(
                "newStatus" to status,
                "alertCode" to "PAYMENT_HELD",
                "origin" to origin,
                "transactionId" to message.id.toString(),
                "idempotencyKey" to caseKey,
            ),
        )

    private fun match(name: String?, score: Double, list: String = "OFAC", entry: String? = "11") =
        ScreenMatch(listType = list, matchedId = entry, matchedName = name, matchScore = score)

    private fun message() = SwiftMessage(
        id = UUID.fromString("5f5f5f5f-0000-4000-8000-000000000002"),
        idempotencyKey = "idem-case-test",
        messageType = SwiftMessageType.MT103,
        senderBic = "ABCDEFGH",
        receiverBic = "IJKLMNOP",
        transactionReference = "TRX-CASE",
        relatedReference = null,
        valueDate = "20260527",
        amount = SwiftMessage.moneyOfMinorUnits(1000, "EUR"),
        orderingCustomerAccount = "DE89370400440532013000",
        orderingCustomerAccountId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
        orderingCustomerName = "Alice",
        beneficiaryAccount = "GB33BUKB20201555555555",
        beneficiaryName = "Bob",
        remittanceInfo = "Invoice 1",
        chargeCode = "SHA",
        priority = SwiftPriority.NORMAL,
        status = SwiftStatus.VALIDATED,
        rawMt = null,
        ackReceivedAt = null,
        rejectionReason = null,
        createdAt = now,
        updatedAt = now,
        createdBy = "carl",
        createdByPerson = "person-carl",
        // Set, so that a notice about screening would show up in these tests.
        customerPartyId = UUID.fromString("5f5f5f5f-0000-4000-8000-000000000003"),
    )

    private companion object {
        /** The number of entries does not decide whether a match can be cleared. */
        val COUNTS = listOf(1, 7, 9, 10)
    }
}
