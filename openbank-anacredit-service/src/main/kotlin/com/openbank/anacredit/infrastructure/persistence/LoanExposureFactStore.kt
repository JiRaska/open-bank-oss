// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.infrastructure.persistence

import com.openbank.anacredit.application.port.out.LoanLifecyclePort
import com.openbank.anacredit.domain.model.LoanLifecycle
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Optional
import java.util.UUID

data class LoanExposureFact(
    val eventId: UUID,
    val sourceReference: String,
    val loanId: UUID,
    val effectiveAt: OffsetDateTime,
    val payload: String,
)

@ApplicationScoped
class LoanExposureFactStore(
    private val sessionFactory: Mutiny.SessionFactory,
    @ConfigProperty(name = "openbank.anacredit.loan-book.facts-since") factsSince: Optional<LocalDate>,
) : LoanLifecyclePort {

    override val completeSince: LocalDate? = factsSince.orElse(null)

    /**
     * A day ends at midnight UTC, the rule lending's loan book uses for a disbursement. A loan older than the
     * facts has no disbursement fact; any other fact of it then proves it existed. Lending records a full
     * repayment as the last REPAID fact with a closed loan, not as ENDED, so the status counts as an end too.
     */
    override suspend fun lifecycleAt(asOf: LocalDate): List<LoanLifecycle> = sessionFactory.withSession { session ->
        session.createNativeQuery(LIFECYCLE_SQL, Array<Any?>::class.java)
            .setParameter("dayEnd", asOf.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC))
            .resultList
    }.map { rows ->
        rows.map { row ->
            val (loan, party, currency) = row
            LoanLifecycle(
                loanId = loan as UUID,
                debtorId = UUID.fromString(party as String),
                currency = currency as String,
                openAtDate = row[OPEN_AT_DATE] as Boolean,
                rescheduledAt = row[RESCHEDULED_AT]?.let { Instant.EPOCH.plus(it as Long, ChronoUnit.MICROS) },
            )
        }
    }.awaitSuspending()

    suspend fun append(fact: LoanExposureFact): Unit = sessionFactory.withTransaction { session ->
        // Bind text so the reactive driver leaves the original JSON numeric tokens intact.
        session.createNativeQuery<Any>(
            """
            INSERT INTO loan_exposure_facts (event_id, source_reference, loan_id, effective_at, payload)
            VALUES (:eventId, :sourceReference, :loanId, :effectiveAt, CAST(CAST(:payload AS text) AS jsonb))
            ON CONFLICT DO NOTHING
            """.trimIndent(),
        )
            .setParameter("eventId", fact.eventId)
            .setParameter("sourceReference", fact.sourceReference)
            .setParameter("loanId", fact.loanId)
            .setParameter("effectiveAt", fact.effectiveAt)
            .setParameter("payload", fact.payload)
            .executeUpdate()
            .flatMap { inserted ->
                if (inserted == 1) Uni.createFrom().item(Unit) else verifyReplay(session, fact)
            }
    }.awaitSuspending()

    private fun verifyReplay(session: Mutiny.Session, fact: LoanExposureFact): Uni<Unit> = session.createNativeQuery(
        """
        SELECT payload = CAST(CAST(:payload AS text) AS jsonb)
        FROM loan_exposure_facts
        WHERE event_id = :eventId AND source_reference = :sourceReference
          AND loan_id = :loanId AND effective_at = :effectiveAt
        """.trimIndent(),
        Boolean::class.javaObjectType,
    )
        .setParameter("eventId", fact.eventId)
        .setParameter("sourceReference", fact.sourceReference)
        .setParameter("loanId", fact.loanId)
        .setParameter("effectiveAt", fact.effectiveAt)
        .setParameter("payload", fact.payload)
        .singleResultOrNull
        .map { matches ->
            require(matches == true) { "Conflicting lending exposure fact replay" }
        }

    private companion object {
        const val OPEN_AT_DATE = 3
        const val RESCHEDULED_AT = 4

        val LIFECYCLE_SQL = """
            SELECT loan_id, party_id, currency, ended_at IS NULL OR ended_at >= :dayEnd AS open_at_date,
                CAST(extract(epoch FROM rescheduled_at) * 1000000 AS bigint) AS rescheduled_micros
            FROM (
                SELECT loan_id, max(payload->>'partyId') AS party_id, max(payload->>'currency') AS currency,
                    min(effective_at) FILTER (WHERE payload->>'kind' = 'DISBURSED') AS disbursed_at,
                    min(effective_at) FILTER (WHERE payload->>'kind' = 'ENDED'
                        OR payload->>'loanStatus' IN ('CLOSED', 'UNWOUND', 'WRITTEN_OFF')) AS ended_at,
                    min(effective_at) FILTER (WHERE payload->>'kind' = 'RESCHEDULED'
                        AND effective_at >= :dayEnd) AS rescheduled_at
                FROM loan_exposure_facts GROUP BY loan_id
            ) loan
            WHERE disbursed_at IS NULL OR disbursed_at < :dayEnd
        """.trimIndent()
    }
}
