// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.swift.application.port.out.DispatchDecision
import com.openbank.swift.application.port.out.DispatchResolutionPort
import com.openbank.swift.application.port.out.SwiftOutboxMessage
import com.openbank.swift.domain.model.DispatchResolution
import com.openbank.swift.domain.model.DispatchResolutionStatus
import com.openbank.swift.domain.model.SchemeAnswer
import com.openbank.swift.domain.model.UnrelatedDebit
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** Native SQL over `swift_dispatch_resolutions` (V18). The message row is always locked first. */
@ApplicationScoped
class DispatchResolutionRepository(private val outboxRepository: SwiftOutboxRepositoryImpl) : DispatchResolutionPort {

    override suspend fun propose(resolution: DispatchResolution, key: String): DispatchResolution =
        Panache.withTransaction {
            Panache.getSession().chain { session ->
                session.lock(resolution.messageId)
                    .chain { _ -> session.select("propose_key = :key", mapOf("key" to key)) }
                    .chain { sameKey -> session.replayOrInsert(sameKey.firstOrNull(), resolution, key) }
            }
        }.awaitSuspending()

    override suspend fun find(id: UUID): DispatchResolution? = Panache.withSession {
        Panache.getSession().chain { session -> session.select("id = :id", mapOf("id" to id)) }
    }.awaitSuspending().firstOrNull()

    override suspend fun listFor(messageId: UUID): List<DispatchResolution> = Panache.withSession {
        Panache.getSession().chain { session ->
            session.select("message_id = :id ORDER BY proposed_at", mapOf("id" to messageId))
        }
    }.awaitSuspending()

    override suspend fun decide(
        id: UUID,
        decision: DispatchDecision,
        outbox: SwiftOutboxMessage?,
        notice: SwiftOutboxMessage?,
    ): DispatchResolution = Panache.withTransaction {
        Panache.getSession().chain { session ->
            session.createNativeQuery<Any>(LOCK_BY_RESOLUTION_SQL).setParameter("id", id).resultList
                .chain { _ -> session.select("id = :id", mapOf("id" to id)) }
                .chain { rows ->
                    val proposed = rows.firstOrNull()?.takeIf { it.status == DispatchResolutionStatus.PROPOSED }
                        ?: conflict("The resolution was decided meanwhile")
                    session.applyAnswer(proposed, decision)
                }
                .chain { _ -> session.storeDecision(id, decision) }
                .chain { _ ->
                    if (outbox == null) {
                        Uni.createFrom().voidItem()
                    } else {
                        outboxRepository.persistRows(outbox, notice)
                    }
                }
                .chain { _ -> session.select("id = :id", mapOf("id" to id)) }
                .map { it.first() }
        }
    }.awaitSuspending()
}

private fun conflict(message: String): Nothing = throw ResourceConflictException(message)

/** The same person repeating the same proposal for the same submission. */
private fun DispatchResolution.repeats(other: DispatchResolution) = messageId == other.messageId &&
    answer == other.answer &&
    evidenceReference == other.evidenceReference &&
    proposedBy == other.proposedBy &&
    schemeDispatchedAt == other.schemeDispatchedAt

private fun Mutiny.Session.lock(messageId: UUID): Uni<List<Any>> =
    createNativeQuery<Any>("SELECT id FROM swift_messages WHERE id = :id FOR UPDATE")
        .setParameter("id", messageId).resultList

private fun Mutiny.Session.select(where: String, parameters: Map<String, Any>): Uni<List<DispatchResolution>> {
    val query = createNativeQuery<Any>("$SELECT WHERE $where")
    parameters.forEach { (name, value) -> query.setParameter(name, value) }
    return query.resultList.map { rows -> rows.map(::toResolution) }
}

private fun Mutiny.Session.replayOrInsert(
    stored: DispatchResolution?,
    resolution: DispatchResolution,
    key: String,
): Uni<DispatchResolution> {
    if (stored != null) {
        if (!stored.repeats(resolution)) conflict("The Idempotency-Key was used for another resolution")
        return Uni.createFrom().item(stored)
    }
    return select("message_id = :id AND status = 'PROPOSED'", mapOf("id" to resolution.messageId)).chain { open ->
        if (open.isNotEmpty()) conflict("Another resolution of this message is waiting for a decision")
        insert(resolution, key)
    }
}

private fun Mutiny.Session.insert(resolution: DispatchResolution, key: String): Uni<DispatchResolution> =
    createNativeMutationQuery(INSERT_SQL)
        .setParameter("id", resolution.id)
        .setParameter("messageId", resolution.messageId)
        .setParameter("answer", resolution.answer.name)
        .setParameter("evidence", resolution.evidenceReference)
        .setParameter("claimedAt", resolution.schemeDispatchedAt)
        .setParameter("proposedBy", resolution.proposedBy)
        .setParameter("proposedByPerson", resolution.proposedByPerson)
        .setParameter("proposedAt", resolution.proposedAt)
        .setParameter("proposeKey", key)
        .executeUpdate()
        .map { if (it == 1) resolution else conflict("The message is no longer waiting for an answer of the scheme") }

/** Applies an approved answer to the message, only while it still carries the claim the answer is about. */
private fun Mutiny.Session.applyAnswer(proposed: DispatchResolution, decision: DispatchDecision): Uni<Int> {
    if (decision.status != DispatchResolutionStatus.APPROVED) return Uni.createFrom().item(0)
    val sql = when (proposed.answer) {
        SchemeAnswer.SENT -> SENT_SQL
        SchemeAnswer.NOT_SENT -> NOT_SENT_SQL
        SchemeAnswer.REFUSED -> REFUSED_SQL
    }
    return createNativeMutationQuery(sql)
        .setParameter("id", proposed.messageId)
        .setParameter("claimedAt", proposed.schemeDispatchedAt)
        .setParameter("at", decision.at)
        .executeUpdate()
        .map { if (it == 1) it else conflict(CHANGED) }
}

private fun Mutiny.Session.storeDecision(id: UUID, decision: DispatchDecision): Uni<Int> =
    createNativeMutationQuery(DECIDE_SQL)
        .setParameter("id", id)
        .setParameter("status", decision.status.name)
        .setParameter("by", decision.by)
        .setParameter("byPerson", decision.byPerson)
        .setParameter("at", decision.at)
        .setParameter("note", decision.note)
        .setParameter("unrelated", UnrelatedDebitsJson.write(decision.unrelatedDebits))
        .executeUpdate()
        .map { if (it == 1) it else conflict("The resolution was decided meanwhile") }

/** Columns in the order of [SELECT]. */
private fun toResolution(row: Any): DispatchResolution {
    val columns = (row as Array<*>).iterator()
    fun text(): String? = columns.next()?.toString()
    fun required(): String = checkNotNull(text()) { "NULL in a NOT NULL column of swift_dispatch_resolutions" }
    fun time(): Instant? = when (val value = columns.next()) {
        null -> null
        is Instant -> value
        is OffsetDateTime -> value.toInstant()
        else -> error("unexpected timestamp type ${value.javaClass.name}")
    }
    return DispatchResolution(
        id = UUID.fromString(required()),
        messageId = UUID.fromString(required()),
        answer = SchemeAnswer.valueOf(required()),
        evidenceReference = required(),
        schemeDispatchedAt = checkNotNull(time()),
        status = DispatchResolutionStatus.valueOf(required()),
        proposedBy = required(),
        proposedByPerson = required(),
        proposedAt = checkNotNull(time()),
        decidedBy = text(),
        decidedByPerson = text(),
        decidedAt = time(),
        decisionNote = text(),
        unrelatedDebits = UnrelatedDebitsJson.read(required()),
    )
}

/** The JSON of `unrelated_debits`. */
private object UnrelatedDebitsJson {
    private val mapper = ObjectMapper()

    fun write(debits: List<UnrelatedDebit>): String = mapper.writeValueAsString(
        debits.map { mapOf("transactionId" to it.transactionId.toString(), "reason" to it.reason) },
    )

    fun read(stored: String): List<UnrelatedDebit> = mapper.readTree(stored).map {
        UnrelatedDebit(UUID.fromString(it.path("transactionId").asText()), it.path("reason").asText())
    }
}

private const val CHANGED = "The message changed, or its booking was stopped or is being handled by hand"

private const val SELECT = "SELECT id, message_id, answer, evidence_reference, scheme_dispatched_at, status, " +
    "proposed_by, proposed_by_person, proposed_at, decided_by, decided_by_person, decided_at, decision_note, " +
    "CAST(unrelated_debits AS text) FROM swift_dispatch_resolutions"

private const val LOCK_BY_RESOLUTION_SQL = "SELECT m.id FROM swift_messages m WHERE m.id = " +
    "(SELECT r.message_id FROM swift_dispatch_resolutions r WHERE r.id = :id) FOR UPDATE"

private const val OPEN_CLAIM = "id = :id AND message_type = 'MT103' AND status = 'VALIDATED' " +
    "AND scheme_dispatched_at = :claimedAt"

private const val INSERT_SQL = "INSERT INTO swift_dispatch_resolutions (id, message_id, answer, evidence_reference, " +
    "scheme_dispatched_at, status, proposed_by, proposed_by_person, proposed_at, propose_key) " +
    "SELECT CAST(:id AS uuid), m.id, CAST(:answer AS text), CAST(:evidence AS text), m.scheme_dispatched_at, " +
    "'PROPOSED', CAST(:proposedBy AS text), CAST(:proposedByPerson AS text), " +
    "CAST(:proposedAt AS timestamptz), CAST(:proposeKey AS text) " +
    "FROM swift_messages m WHERE m.id = :messageId AND m.message_type = 'MT103' AND m.status = 'VALIDATED' " +
    "AND m.scheme_dispatched_at = :claimedAt"

/** A booking that was proven or waived is final, whatever the scheme says. */
private const val NOT_BOOKED = "booking_proven_at IS NULL AND booking_waived_at IS NULL"

/**
 * A stop with the reason of an operator decision may be cleared. Any other stop means that somebody is
 * handling the booking by hand.
 */
private const val NOT_HANDLED_BY_HAND = "$NOT_BOOKED AND (booking_redrive_stopped_at IS NULL " +
    "OR booking_redrive_stop_reason IN ('operator-ack', 'operator-reject'))"

private const val CLEAR_STOP = "booking_redrive_stopped_at = NULL, booking_redrive_stop_reason = NULL"

/** From here the settlement re-drive books the message under its own key. */
private const val SENT_SQL = "UPDATE swift_messages SET status = 'SENT', " +
    "booking_first_due_at = scheme_dispatched_at, booking_clock_covered = TRUE, $CLEAR_STOP, " +
    "updated_at = :at, version = version + 1 WHERE $OPEN_CLAIM AND $NOT_HANDLED_BY_HAND"

/**
 * The sweep takes the message through every check again, or rejects it when its value date is too old. It is
 * then submitted and booked, so the same guards apply as for SENT.
 */
private const val NOT_SENT_SQL = "UPDATE swift_messages SET scheme_dispatched_at = NULL, " +
    "debtor_standing_attempts = 0, debtor_standing_next_at = :at, release_window_started_at = :at, $CLEAR_STOP, " +
    "updated_at = :at, version = version + 1 WHERE $OPEN_CLAIM AND $NOT_HANDLED_BY_HAND"

/** The same reason as a refusal the scheme answers directly. */
private const val REFUSED_SQL = "UPDATE swift_messages SET status = 'REJECTED', " +
    "rejection_reason = 'scheme reject (pacs.002): unspecified', updated_at = :at, version = version + 1 " +
    "WHERE $OPEN_CLAIM AND $NOT_BOOKED"

/** Cast to text before jsonb: a string bound as jsonb is stored as a JSON string, not as the array it holds. */
private const val DECIDE_SQL = "UPDATE swift_dispatch_resolutions SET status = :status, decided_by = :by, " +
    "decided_by_person = :byPerson, decided_at = :at, decision_note = :note, " +
    "unrelated_debits = CAST(CAST(:unrelated AS text) AS jsonb) WHERE id = :id AND status = 'PROPOSED'"
