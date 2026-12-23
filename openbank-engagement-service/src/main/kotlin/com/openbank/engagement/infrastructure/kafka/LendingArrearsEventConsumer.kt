// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.engagement.infrastructure.kafka

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.engagement.application.port.out.AdverseStateRepository
import com.openbank.engagement.application.port.out.LoanArrearsRepository
import com.openbank.engagement.application.port.out.PartyArrearsPort
import com.openbank.engagement.domain.model.AdverseState
import com.openbank.libs.messaging.EventRetry
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.jboss.logging.Logger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * Consumes `openbank-lending-service`'s `loan.stage_changed` and materialises the
 * [AdverseState.ARREARS] half of ADR-0220 D3.5's targeting exclusion (`ResolveSurfaceUseCase`
 * previously always constructed an empty adverse-state set — see its own comment). `partyId` was
 * added to this event's payload for exactly this consumer (`openbank-lending-service`'s
 * `LendingService.kt`) — an additive field, harmless to the existing `LoanStageEventConsumer` in
 * anacredit-service, which reads the same topic via `ObjectMapper.readTree` and ignores unknown
 * fields.
 *
 * The event describes one loan. Observations are stored per `loanId`. The party exclusion
 * clears only when no stored loan is overdue AND lending reports that no open loan of the
 * party is past due (#19255). An unobserved sibling is invisible in the observation table, so
 * the observation table alone must not clear the exclusion. A lending read that fails is
 * retried and does not clear. A late or repeated event whose `occurredAt` (or `asOf`, when
 * `occurredAt` is absent) is not strictly newer than the stored observation is ignored.
 *
 * This consumer only sees a message on a genuine IFRS 9 stage transition (the emit guard in
 * `LendingService.kt` is unconditional on `prior.stage != snapshot.stage`), so the state is a
 * coarse "as of the last stage change" signal, not a continuously fresh DPD feed. Good enough for
 * a targeting exclusion; do not read it as a live delinquency metric.
 *
 * Poison-pill safe for a MALFORMED event: an unparseable payload, or a missing partyId, loanId,
 * daysPastDue or observation time, is logged and acked, because replaying it fails identically
 * forever. A failure of the write is the opposite case and is retried, then rethrown for the DLQ —
 * see [withBoundedRetry] (#5698).
 */
@ApplicationScoped
class LendingArrearsEventConsumer(
    private val adverseState: AdverseStateRepository,
    private val loanArrears: LoanArrearsRepository,
    private val partyArrears: PartyArrearsPort,
    private val objectMapper: ObjectMapper,
) {
    private val log = Logger.getLogger(LendingArrearsEventConsumer::class.java)

    @Incoming("lending-events-in")
    suspend fun consume(payload: String) {
        val signal = parse(payload) ?: return
        EventRetry.withRetry(log, "arrears exclusion for party ${signal.partyId} (dpd=${signal.daysPastDue})", null) {
            val partyStillOverdue = loanArrears.record(
                signal.loanId,
                signal.partyId,
                signal.daysPastDue > 0,
                signal.observedAt,
            )
            if (partyStillOverdue) {
                adverseState.setActive(signal.partyId, AdverseState.ARREARS, Instant.now())
            } else if (partyArrears.hasOverdueLoan(signal.partyId)) {
                // The observation table only knows loans that have emitted a stage change.
                adverseState.setActive(signal.partyId, AdverseState.ARREARS, Instant.now())
            } else {
                adverseState.clearActive(signal.partyId, AdverseState.ARREARS)
            }
        }
    }

    /** Parsing + routing only — every outcome here is unretryable, so a null means "ack and move on". */
    // TooGenericExceptionCaught: whatever Jackson or UUID.fromString throws, a malformed payload is
    // the same unretryable poison pill. ReturnCount: one guard per required field reads far better
    // than folding the conditions together.
    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    private fun parse(payload: String): ArrearsSignal? {
        val node = try {
            objectMapper.readTree(payload)
        } catch (e: Exception) {
            log.errorf(e, "Failed to parse loan.stage_changed event: %.300s", payload)
            return null
        }
        // topic carries only loan.stage_changed today, but check
        if (node.path("eventType").asText() != "loan.stage_changed") return null

        val partyId = uuidField(node, "partyId")
        if (partyId == null) {
            log.warnf("loan.stage_changed missing/unparseable partyId, skipping: %.300s", payload)
            return null
        }
        val loanId = uuidField(node, "loanId")
        if (loanId == null) {
            log.warnf("loan.stage_changed missing/unparseable loanId, skipping: %.300s", payload)
            return null
        }
        val daysPastDue = node.path("daysPastDue").asInt(-1)
        if (daysPastDue < 0) {
            log.warnf("loan.stage_changed missing/unparseable daysPastDue, skipping: %.300s", payload)
            return null
        }
        val observedAt = observedAt(node)
        if (observedAt == null) {
            log.warnf("loan.stage_changed missing/unparseable observation time, skipping: %.300s", payload)
            return null
        }
        return ArrearsSignal(loanId, partyId, daysPastDue, observedAt)
    }

    private fun uuidField(node: JsonNode, field: String): UUID? =
        runCatching { node.path(field).asText(null)?.let(UUID::fromString) }.getOrNull()

    /**
     * Production `occurredAt` is an instant. Production `asOf` is a date (`2026-07-01`); older
     * fixtures sometimes wrote `asOf` as an instant. Prefer `occurredAt`, then accept either form
     * of `asOf`.
     */
    private fun observedAt(node: JsonNode): Instant? {
        parseInstant(node.path("occurredAt").asText(null))?.let { return it }
        val asOf = node.path("asOf").asText(null) ?: return null
        parseInstant(asOf)?.let { return it }
        return runCatching { LocalDate.parse(asOf).atStartOfDay(ZoneOffset.UTC).toInstant() }.getOrNull()
    }

    private fun parseInstant(raw: String?): Instant? = raw?.let { runCatching { Instant.parse(it) }.getOrNull() }

    private data class ArrearsSignal(
        val loanId: UUID,
        val partyId: UUID,
        val daysPastDue: Int,
        val observedAt: Instant,
    )
}
