// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.persistence.repository

import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.swift.application.port.out.SwiftOutboxMessage
import com.openbank.swift.application.port.out.SwiftScreeningCasePort
import com.openbank.swift.application.port.out.SwiftScreeningHoldQuery
import com.openbank.swift.domain.model.ScreeningCase
import com.openbank.swift.domain.model.ScreeningCaseVerdict
import com.openbank.swift.domain.model.ScreeningDecisionOutcome
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** Native SQL over `swift_screening_cases` (V17). The message row is always locked first. */
@ApplicationScoped
class SwiftScreeningCaseRepository(private val outboxRepository: SwiftOutboxRepositoryImpl) :
    SwiftScreeningCasePort,
    SwiftScreeningHoldQuery {

    override suspend fun record(case: ScreeningCase, heldEvent: (ScreeningCase) -> SwiftOutboxMessage): ScreeningCase =
        Panache.withTransaction {
            Panache.getSession().chain { session ->
                session.lockMessage(case.messageId)
                    .chain { _ -> session.sameUndecided(case) }
                    .chain { stored ->
                        when {
                            stored != null -> Uni.createFrom().item(stored)

                            case.verdict == ScreeningCaseVerdict.HOLD -> session.insertHold(
                                case,
                                heldEvent,
                                outboxRepository,
                            )

                            else -> session.insert(case)
                        }
                    }
                    .chain { recorded ->
                        if (recorded.verdict == ScreeningCaseVerdict.HOLD) {
                            session.createNativeMutationQuery(OFF_SCHEDULE_SQL)
                                .setParameter("id", recorded.messageId).executeUpdate().replaceWith(recorded)
                        } else {
                            Uni.createFrom().item(recorded)
                        }
                    }
            }
        }.awaitSuspending()

    override suspend fun findHold(messageId: UUID, review: Int): ScreeningCase? = Panache.withSession {
        Panache.getSession().chain { session ->
            session.createNativeQuery<Any>("$SELECT WHERE message_id = :messageId AND review = :review")
                .setParameter("messageId", messageId).setParameter("review", review).resultList
        }
    }.awaitSuspending().firstOrNull()?.let(::toCase)

    override suspend fun clearedFindings(messageId: UUID, alertCode: String): Set<String> = Panache.withSession {
        Panache.getSession().chain { session ->
            session.createNativeQuery<Any>(CLEARED_SQL)
                .setParameter("messageId", messageId).setParameter("alertCode", alertCode).resultList
        }
    }.awaitSuspending().flatMap { splitFindings(it.toString()) }.toSet()

    override suspend fun dueUnopened(now: Instant, limit: Int): List<ScreeningCase> = Panache.withSession {
        Panache.getSession().chain { session ->
            session.createNativeQuery<Any>(DUE_SQL)
                .setParameter("now", now)
                .setParameter("limit", limit.coerceAtLeast(1))
                .resultList
        }
    }.awaitSuspending().map(::toCase)

    override suspend fun markOpened(caseId: UUID, at: Instant) {
        update(OPENED_SQL, caseId, at)
    }

    override suspend fun postpone(caseId: UUID, nextAt: Instant, again: SwiftOutboxMessage?) {
        update(POSTPONE_SQL, caseId, nextAt) {
            if (again == null) Uni.createFrom().voidItem() else outboxRepository.persistWithinCurrentTransaction(again)
        }
    }

    override suspend fun decide(caseId: UUID, decision: ScreeningDecisionOutcome, at: Instant): Boolean =
        Panache.withTransaction {
            Panache.getSession().chain { session ->
                session.createNativeQuery<Any>(LOCK_BY_CASE_SQL).setParameter("id", caseId).resultList
                    .chain { _ ->
                        session.createNativeMutationQuery(DECIDE_SQL)
                            .setParameter("id", caseId)
                            .setParameter("decision", decision.name)
                            .setParameter("at", at)
                            .executeUpdate()
                    }
                    .chain { written ->
                        if (written == 1 && decision == ScreeningDecisionOutcome.CLEARED) {
                            session.createNativeMutationQuery(RESUME_SQL)
                                .setParameter("id", caseId).setParameter("at", at)
                                .executeUpdate().replaceWith(written)
                        } else {
                            Uni.createFrom().item(written)
                        }
                    }
            }
        }.awaitSuspending() == 1

    override suspend fun oldestHeldSince(): Instant? = oldest(HELD_SQL)

    override suspend fun oldestNotClearableSince(): Instant? = oldest(NOT_CLEARABLE_SQL)

    override suspend fun oldestUnopenedSince(): Instant? = oldest(UNOPENED_SQL)
}

private suspend fun oldest(sql: String): Instant? = Panache.withSession {
    Panache.getSession().chain { session -> session.createNativeQuery<Any>(sql).resultList }
}.awaitSuspending().firstOrNull()?.let(::toInstant)

/** Runs [andThen] in the same transaction, only when a row was changed. */
private suspend fun update(
    sql: String,
    caseId: UUID,
    at: Instant,
    andThen: () -> Uni<*> = { Uni.createFrom().voidItem() },
) {
    Panache.withTransaction {
        Panache.getSession().chain { session ->
            session.createNativeMutationQuery(sql).setParameter("id", caseId).setParameter("at", at).executeUpdate()
                .chain { rows -> if (rows == 1) andThen().replaceWith(rows) else Uni.createFrom().item(rows) }
        }
    }.awaitSuspending()
}

private fun Mutiny.Session.lockMessage(id: UUID): Uni<List<Any>> =
    createNativeQuery<Any>("SELECT id FROM swift_messages WHERE id = :id FOR UPDATE").setParameter("id", id).resultList

private fun Mutiny.Session.sameUndecided(case: ScreeningCase): Uni<ScreeningCase?> =
    createNativeQuery<Any>("$SELECT WHERE $SAME_UNDECIDED")
        .setParameter("messageId", case.messageId)
        .setParameter("alertCode", case.alertCode)
        .setParameter("verdict", case.verdict.name)
        .setParameter("findings", joinFindings(case.findings))
        .resultList
        .map { rows -> rows.firstOrNull()?.let(::toCase) }

private fun Mutiny.Session.insert(case: ScreeningCase): Uni<ScreeningCase> = createNativeMutationQuery(INSERT_SQL)
    .setParameter("id", case.id)
    .setParameter("messageId", case.messageId)
    .setParameter("verdict", case.verdict.name)
    .setParameter("alertCode", case.alertCode)
    .setParameter("riskLevel", case.riskLevel.name)
    // Empty text stands for "none": a null parameter of a native query has no type to bind.
    .setParameter("alertDetail", case.alertDetail.orEmpty())
    .setParameter("matchedEntity", case.matchedEntity.orEmpty())
    .setParameter("findings", joinFindings(case.findings))
    // 0 stands for "none", as the empty text does above.
    .setParameter("review", case.review ?: 0)
    .setParameter("heldEvent", case.heldEvent.orEmpty())
    .setParameter("at", case.createdAt)
    .executeUpdate()
    .replaceWith(case)

/** The message row is locked, so two holds of one message cannot get the same number. */
private fun Mutiny.Session.insertHold(
    case: ScreeningCase,
    heldEvent: (ScreeningCase) -> SwiftOutboxMessage,
    outbox: SwiftOutboxRepositoryImpl,
): Uni<ScreeningCase> = createNativeQuery<Any>(NEXT_REVIEW_SQL).setParameter("messageId", case.messageId).resultList
    .chain { rows ->
        val hold = case.copy(review = rows.first().toString().toInt())
        val event = heldEvent(hold)
        insert(hold.copy(heldEvent = event.payload))
            .chain { stored -> outbox.persistWithinCurrentTransaction(event).replaceWith(stored) }
    }

private fun joinFindings(findings: Set<String>): String = findings.sorted().joinToString(",")

private fun splitFindings(stored: String): Set<String> = stored.split(",").filter { it.isNotEmpty() }.toSet()

private fun toInstant(value: Any): Instant = when (value) {
    is Instant -> value
    is OffsetDateTime -> value.toInstant()
    else -> error("unexpected timestamp type ${value.javaClass.name}")
}

/** Columns in the order of [SELECT]. */
private fun toCase(row: Any): ScreeningCase {
    val columns = (row as Array<*>).iterator()
    fun text(): String? = columns.next()?.toString()
    fun required(): String = checkNotNull(text()) { "NULL in a NOT NULL column of swift_screening_cases" }
    return ScreeningCase(
        id = UUID.fromString(required()),
        messageId = UUID.fromString(required()),
        verdict = ScreeningCaseVerdict.valueOf(required()),
        alertCode = required(),
        riskLevel = AmlCaseSeverity.valueOf(required()),
        alertDetail = text(),
        matchedEntity = text(),
        findings = splitFindings(required()),
        createdAt = toInstant(checkNotNull(columns.next())),
        caseAttempts = required().toInt(),
        decision = text()?.let(ScreeningDecisionOutcome::valueOf),
        review = text()?.toInt(),
        heldEvent = text(),
    )
}

private const val SELECT = "SELECT id, message_id, verdict, alert_code, risk_level, alert_detail, matched_entity, " +
    "findings, created_at, case_attempts, decision, review, held_event FROM swift_screening_cases"

private const val NEXT_REVIEW_SQL = "SELECT COALESCE(MAX(review), 0) + 1 FROM swift_screening_cases " +
    "WHERE message_id = :messageId"

private const val SAME_UNDECIDED = "message_id = :messageId AND alert_code = :alertCode AND verdict = :verdict " +
    "AND findings = :findings AND decision IS NULL ORDER BY created_at LIMIT 1"

private const val INSERT_SQL = "INSERT INTO swift_screening_cases (id, message_id, verdict, alert_code, risk_level, " +
    "alert_detail, matched_entity, findings, review, held_event, created_at, case_next_at) " +
    "VALUES (:id, :messageId, :verdict, " +
    ":alertCode, :riskLevel, NULLIF(:alertDetail, ''), NULLIF(:matchedEntity, ''), :findings, " +
    "NULLIF(CAST(:review AS integer), 0), NULLIF(:heldEvent, ''), :at, " +
    // The first attempt runs right after this insert; the sweep takes over if it does not finish. The case of
    // a hold is opened through two outboxes, so it gets more time.
    "CAST(:at AS timestamptz) + " +
    "CASE CAST(:verdict AS text) WHEN 'HOLD' THEN interval '5 minutes' ELSE interval '1 minute' END)"

private const val UNSENT = "message_type = 'MT103' AND status = 'VALIDATED' AND scheme_dispatched_at IS NULL"

private const val OFF_SCHEDULE_SQL = "UPDATE swift_messages SET debtor_standing_next_at = NULL " +
    "WHERE id = :id AND $UNSENT"

private const val CLEARED_SQL = "SELECT latest.findings FROM (SELECT findings, decision FROM swift_screening_cases " +
    "WHERE message_id = :messageId AND alert_code = :alertCode AND verdict = 'HOLD' " +
    "ORDER BY review DESC LIMIT 1) latest WHERE latest.decision = 'CLEARED'"

private const val PENDING = "case_opened_at IS NULL AND decision IS NULL"

private const val DUE_SQL = "$SELECT WHERE $PENDING AND case_next_at <= :now " +
    "ORDER BY case_next_at LIMIT :limit"

private const val OPENED_SQL = "UPDATE swift_screening_cases SET case_opened_at = :at, alert_detail = NULL, " +
    "matched_entity = NULL, held_event = NULL WHERE id = :id AND case_opened_at IS NULL"

private const val POSTPONE_SQL = "UPDATE swift_screening_cases SET case_attempts = case_attempts + 1, " +
    "case_next_at = :at WHERE id = :id AND case_opened_at IS NULL"

private const val LOCK_BY_CASE_SQL = "SELECT m.id FROM swift_messages m WHERE m.id = " +
    "(SELECT c.message_id FROM swift_screening_cases c WHERE c.id = :id) FOR UPDATE"

private const val DECIDE_SQL = "UPDATE swift_screening_cases SET decision = :decision, decided_at = :at " +
    "WHERE id = :id AND decision IS NULL"

private const val RESUME_SQL =
    "UPDATE swift_messages SET debtor_standing_next_at = :at, debtor_standing_attempts = 0, " +
        "release_window_started_at = :at WHERE $UNSENT AND id = " +
        "(SELECT c.message_id FROM swift_screening_cases c WHERE c.id = :id AND c.verdict = 'HOLD')"

/** A cleared message that never got its next check would still count here, so it cannot be forgotten. */
private const val HELD_FROM = "SELECT c.created_at FROM swift_screening_cases c JOIN swift_messages m " +
    "ON m.id = c.message_id WHERE c.verdict = 'HOLD' AND m.status = 'VALIDATED' " +
    "AND m.scheme_dispatched_at IS NULL AND m.debtor_standing_next_at IS NULL"

private const val HELD_SQL = "$HELD_FROM ORDER BY c.created_at LIMIT 1"

/** A sanctions hit without findings is one that cannot be cleared. Other holds have none either, but can be retried. */
private const val NOT_CLEARABLE_SQL = "$HELD_FROM AND c.alert_code = 'SANCTIONS_HIT' AND c.findings = '' " +
    "AND c.review = (SELECT MAX(l.review) FROM swift_screening_cases l WHERE l.message_id = c.message_id) " +
    "ORDER BY c.created_at LIMIT 1"

/** A hold counts only while its message waits; its case is still asked for after an operator rejected the message. */
private const val UNOPENED_SQL = "SELECT c.created_at FROM swift_screening_cases c JOIN swift_messages m " +
    "ON m.id = c.message_id WHERE $PENDING AND (c.verdict = 'REJECT' OR m.status = 'VALIDATED') " +
    "ORDER BY c.created_at LIMIT 1"
