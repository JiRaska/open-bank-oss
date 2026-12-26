// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.persistence.repository

import com.openbank.lending.application.port.out.ExposureQualityRepository
import com.openbank.lending.application.port.out.ForbearanceMeasureRepository
import com.openbank.lending.domain.model.ExposureQualityLine
import com.openbank.lending.domain.model.ExposureQualityReport
import com.openbank.lending.domain.model.ForbearanceMeasure
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.lending.Ifrs9Stage
import io.quarkus.hibernate.reactive.panache.common.WithSession
import io.quarkus.hibernate.reactive.panache.common.WithTransaction
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime

@ApplicationScoped
class ExposureQualityRepositoryImpl(private val sf: Mutiny.SessionFactory) :
    ForbearanceMeasureRepository,
    ExposureQualityRepository {

    @WithTransaction
    override fun record(measure: ForbearanceMeasure): Uni<Unit> = sf.withTransaction { s ->
        s.createNativeQuery<Any>(
            """
            INSERT INTO loan_forbearance_measure
                (id, loan_id, loan_version, granted_on, was_non_performing, granted_by, recorded_at)
            VALUES (:id, :loan, :version, :grantedOn, CAST(CAST(:nonPerforming AS text) AS boolean),
                :grantedBy, :recordedAt)
            ON CONFLICT (loan_id, loan_version) DO UPDATE SET granted_on = EXCLUDED.granted_on,
                was_non_performing = EXCLUDED.was_non_performing, granted_by = EXCLUDED.granted_by,
                recorded_at = EXCLUDED.recorded_at
            """.trimIndent(),
        )
            .setParameter("id", Ids.newId())
            .setParameter("loan", measure.loanId.value)
            .setParameter("version", measure.loanVersion)
            .setParameter("grantedOn", measure.grantedOn)
            .setParameter("nonPerforming", measure.wasNonPerforming?.toString())
            .setParameter("grantedBy", measure.grantedBy)
            .setParameter("recordedAt", measure.recordedAt)
            .executeUpdate()
            .replaceWith(Unit)
    }

    /** One session, so the reads see one connection; every read is of rows already committed. */
    @WithSession
    override fun reportAt(asOf: LocalDate): Uni<ExposureQualityReport> = sf.withSession { s ->
        val endOfDay = asOf.plusDays(1).atStartOfDay(AccountingClock.BANK_ZONE).toOffsetDateTime()
        cycleStatus(s, asOf).flatMap { status ->
            count(s, UNASSESSED_SQL, asOf, endOfDay).flatMap { missing ->
                count(s, FOREIGN_SECURITY_SQL, asOf, endOfDay).flatMap { foreign ->
                    count(s, WITHOUT_MEASURE_SQL, asOf, endOfDay).flatMap { unrecorded ->
                        lines(s, asOf, endOfDay)
                            .map { ExposureQualityReport(asOf, status, missing, foreign, unrecorded, it) }
                    }
                }
            }
        }
    }

    private fun cycleStatus(s: Mutiny.Session, asOf: LocalDate): Uni<String?> = s.createNativeQuery<String>(
        "SELECT CAST(status AS text) FROM provisioning_cycle_run WHERE period = :asOf",
        String::class.java,
    ).setParameter("asOf", asOf).resultList.map { it.firstOrNull() }

    /** Every count statement binds the report date and the end of that day in the bank's zone. */
    private fun count(s: Mutiny.Session, sql: String, asOf: LocalDate, endOfDay: OffsetDateTime): Uni<Long> =
        // The exact boxed type: Hibernate Reactive reads a result declared as Number as binary and fails.
        s.createNativeQuery(sql, Long::class.javaObjectType)
            .setParameter("asOf", asOf)
            .setParameter("endOfDay", endOfDay)
            .singleResult

    private fun lines(s: Mutiny.Session, asOf: LocalDate, endOfDay: OffsetDateTime): Uni<List<ExposureQualityLine>> =
        s.createNativeQuery(LINES_SQL, Array<Any?>::class.java)
            .setParameter("asOf", asOf)
            .setParameter("endOfDay", endOfDay)
            .resultList
            .map { rows -> rows.map(::toLine) }

    @Suppress("MagicNumber") // positional columns of LINES_SQL
    private fun toLine(row: Array<Any?>) = ExposureQualityLine(
        currency = row[0] as String,
        stage = Ifrs9Stage.valueOf(row[1] as String),
        daysPastDue = (row[2] as Number).toInt(),
        forborne = row[3] as Boolean,
        nonPerformingBeforeForbearance = row[4]?.let { it as Boolean },
        nonPerformingSinceForbearance = row[5] as Boolean,
        demonstrationModel = row[6] as Boolean,
        loans = (row[7] as Number).toLong(),
        outstandingPrincipal = row[8] as BigDecimal,
        expectedCreditLoss = row[9] as BigDecimal,
        collateralReceived = row[10] as BigDecimal,
        guaranteesReceived = row[11] as BigDecimal,
    )

    private companion object {
        /**
         * Lending keeps no status history, so a loan closed since counts only when a later assessment
         * proves it was still on the book after the report date.
         */
        val UNASSESSED_SQL = """
            SELECT count(*) FROM loan l
            WHERE l.disbursed_at < :endOfDay
              AND (l.status NOT IN ('CLOSED', 'WRITTEN_OFF', 'UNWOUND', 'SETTLED', 'WITHDRAWN')
                OR EXISTS (SELECT 1 FROM loan_provisioning n WHERE n.loan_id = l.id AND n.as_of > :asOf))
              AND NOT EXISTS (SELECT 1 FROM loan_provisioning p WHERE p.loan_id = l.id AND p.as_of = :asOf)
        """.trimIndent()

        val FOREIGN_SECURITY_SQL = """
            SELECT count(DISTINCT c.loan_id) FROM collateral c
            JOIN loan_provisioning p ON p.loan_id = c.loan_id AND p.as_of = :asOf
            WHERE c.currency <> p.currency AND c.status = 'APPROVED' AND c.decided_at < :endOfDay
              AND (c.released_at IS NULL OR c.released_at >= :endOfDay)
        """.trimIndent()

        /** An instance older than V42 can still serve a reschedule during a rollout: event, no measure. */
        val WITHOUT_MEASURE_SQL = """
            SELECT count(DISTINCT o.aggregate_id) FROM lending_outbox o
            JOIN loan_provisioning p ON p.loan_id = o.aggregate_id AND p.as_of = :asOf
            WHERE o.event_type = 'loan.rescheduled' AND o.created_at < :endOfDay
              AND NOT EXISTS (SELECT 1 FROM loan_forbearance_measure m
                WHERE m.loan_id = o.aggregate_id AND m.granted_on <= :asOf)
        """.trimIndent()

        /**
         * DISTINCT ON: a legacy monthly row (yyyy-MM) and the daily row may share one as_of date.
         * The caps are per loan, so they are applied before the sum. bool_or over the measures is
         * three-valued on purpose: any known "yes" wins, otherwise one unknown keeps it unknown.
         */
        val LINES_SQL = """
            WITH assessed AS (
                SELECT DISTINCT ON (loan_id) loan_id, currency, stage, days_past_due, model_version,
                    outstanding_balance, expected_credit_loss,
                    greatest(outstanding_balance - expected_credit_loss, 0) AS carrying
                FROM loan_provisioning WHERE as_of = :asOf
                ORDER BY loan_id, created_at DESC, id DESC
            ), forbearance AS (
                SELECT loan_id, min(granted_on) AS first_granted_on, CASE
                    WHEN bool_or(was_non_performing) THEN true
                    WHEN bool_or(was_non_performing IS NULL) THEN NULL
                    ELSE false END AS was_non_performing
                FROM loan_forbearance_measure WHERE granted_on <= :asOf GROUP BY loan_id
            ), security AS (
                SELECT loan_id, currency,
                    coalesce(sum(market_value) FILTER (WHERE type <> 'GUARANTEE'), 0) AS collateral,
                    coalesce(sum(market_value) FILTER (WHERE type = 'GUARANTEE'), 0) AS guarantees
                FROM collateral
                WHERE status = 'APPROVED' AND decided_at < :endOfDay
                  AND (released_at IS NULL OR released_at >= :endOfDay)
                GROUP BY loan_id, currency
            ), exposure AS (
                SELECT a.*, f.loan_id IS NOT NULL AS forborne, f.was_non_performing,
                    EXISTS (SELECT 1 FROM loan_provisioning h WHERE h.loan_id = a.loan_id AND h.stage = 'STAGE_3'
                        AND h.as_of BETWEEN f.first_granted_on AND :asOf) AS non_performing_since,
                    least(coalesce(c.collateral, 0), a.carrying) AS collateral_used,
                    coalesce(c.guarantees, 0) AS guarantees
                FROM assessed a
                LEFT JOIN forbearance f ON f.loan_id = a.loan_id
                LEFT JOIN security c ON c.loan_id = a.loan_id AND c.currency = a.currency
            )
            SELECT CAST(currency AS text), CAST(stage AS text), days_past_due, forborne, was_non_performing,
                non_performing_since,
                (model_version LIKE 'noop-%' OR model_version = 'unknown') AS demonstration, count(*),
                sum(outstanding_balance), sum(expected_credit_loss), sum(collateral_used),
                sum(least(guarantees, carrying - collateral_used))
            FROM exposure
            GROUP BY 1, 2, 3, 4, 5, 6, 7
            ORDER BY 1, 2, 3, 4, 5 NULLS FIRST, 6, 7
        """.trimIndent()
    }
}
