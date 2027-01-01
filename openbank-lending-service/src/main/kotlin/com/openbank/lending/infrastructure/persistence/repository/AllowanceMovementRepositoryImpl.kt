// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.persistence.repository

import com.openbank.lending.application.port.out.AllowanceMovementRepository
import com.openbank.lending.domain.model.AllowanceMovementLine
import com.openbank.lending.domain.model.AllowanceMovementReport
import com.openbank.lending.domain.model.StageTransferLine
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.lending.Ifrs9Stage
import io.quarkus.hibernate.reactive.panache.common.WithSession
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.LocalDate

@ApplicationScoped
class AllowanceMovementRepositoryImpl(private val sf: Mutiny.SessionFactory) : AllowanceMovementRepository {

    @WithSession
    override fun movements(from: LocalDate, to: LocalDate): Uni<AllowanceMovementReport> = sf.withSession { s ->
        cycleStatus(s, to).flatMap { status ->
            counts(s, from, to).flatMap { counts ->
                rows(s, LINES_SQL, from, to).flatMap { lines ->
                    rows(s, TRANSFERS_SQL, from, to).map { transfers ->
                        report(from, to, status, counts, lines.map(::toLine), transfers.map(::toTransfer))
                    }
                }
            }
        }
    }

    private fun cycleStatus(s: Mutiny.Session, to: LocalDate): Uni<String?> = s.createNativeQuery<String>(
        "SELECT CAST(status AS text) FROM provisioning_cycle_run WHERE period = :to",
        String::class.java,
    ).setParameter("to", to).resultList.map { it.firstOrNull() }

    private fun rows(s: Mutiny.Session, sql: String, from: LocalDate, to: LocalDate): Uni<List<Array<Any?>>> =
        s.createNativeQuery(sql, Array<Any?>::class.java)
            .setParameter("from", from)
            .setParameter("to", to)
            .setParameter("startOfPeriod", from.atStartOfDay(AccountingClock.BANK_ZONE).toOffsetDateTime())
            .resultList

    private fun counts(s: Mutiny.Session, from: LocalDate, to: LocalDate): Uni<Array<Any?>> =
        s.createNativeQuery(COUNTS_SQL, Array<Any?>::class.java)
            .setParameter("from", from)
            .setParameter("to", to)
            .setParameter("startOfPeriod", from.atStartOfDay(AccountingClock.BANK_ZONE).toOffsetDateTime())
            .setParameter("endOfPeriod", to.plusDays(1).atStartOfDay(AccountingClock.BANK_ZONE).toOffsetDateTime())
            .singleResult

    @Suppress("MagicNumber", "LongParameterList") // positional columns of COUNTS_SQL
    private fun report(
        from: LocalDate,
        to: LocalDate,
        status: String?,
        counts: Array<Any?>,
        lines: List<AllowanceMovementLine>,
        transfers: List<StageTransferLine>,
    ) = AllowanceMovementReport(
        from = from,
        to = to,
        cycleStatus = status,
        unassessedLoans = (counts[0] as Number).toLong(),
        endedLoansWithoutRelease = (counts[1] as Number).toLong(),
        loansModified = (counts[2] as Number).toLong(),
        loansWithModelChange = (counts[3] as Number).toLong(),
        loansOnDemonstrationModel = (counts[4] as Number).toLong(),
        lines = lines,
        transfers = transfers,
    )

    @Suppress("MagicNumber") // positional columns of LINES_SQL
    private fun toLine(row: Array<Any?>) = AllowanceMovementLine(
        currency = row[0] as String,
        stage = Ifrs9Stage.valueOf(row[1] as String),
        opening = row[2] as BigDecimal,
        origination = row[3] as BigDecimal,
        firstAssessment = row[4] as BigDecimal,
        creditRiskChange = row[5] as BigDecimal,
        derecognition = row[6] as BigDecimal,
        writeOff = row[7] as BigDecimal,
        closing = row[8] as BigDecimal,
    )

    @Suppress("MagicNumber") // positional columns of TRANSFERS_SQL
    private fun toTransfer(row: Array<Any?>) = StageTransferLine(
        currency = row[0] as String,
        fromStage = Ifrs9Stage.valueOf(row[1] as String),
        toStage = Ifrs9Stage.valueOf(row[2] as String),
        loans = (row[3] as Number).toLong(),
        outstandingPrincipal = row[4] as BigDecimal,
    )

    private companion object {
        /**
         * One row per loan with an allowance record by the closing day, unless it was released before the
         * period. "last" is the latest assessment by the closing day, "base" the one the period starts
         * from: the latest before it, or the first one in it. The order is the one the provisioning
         * cycle takes its own baseline in, so the differences here are the amounts it queued for posting.
         *
         * "exits" holds the recorded releases and the voids of a ledger backfill, which offset the
         * provisioning legs in the ledger and queue no release. Releases recorded before they were dated by
         * the bank day may precede their assessment by a day; they count from the day of the assessment.
         * A void finished under a second request keeps the date of the first, the one its marker names.
         */
        val BOOK_CTE = """
            WITH exits AS (
                SELECT r.loan_id, r.amount, greatest(r.released_on, p.as_of) AS ended_on
                FROM loan_allowance_release r JOIN loan_provisioning p ON p.id = r.provisioning_id
                UNION ALL
                SELECT v.loan_id, NULL, q.void_date
                FROM loan_ledger_void v
                JOIN ledger_backfill_void_request q ON q.id = v.void_request_id
                JOIN loan l ON l.id = v.loan_id AND l.status = 'UNWOUND'
                WHERE NOT EXISTS (SELECT 1 FROM loan_allowance_release r WHERE r.loan_id = v.loan_id)
            ), book AS (
                SELECT l.id, l.status, l.disbursed_at >= :startOfPeriod AS disbursed_in_period,
                    last.currency, last.stage, last.expected_credit_loss AS ecl, last.outstanding_balance,
                    last.model_version, last.as_of,
                    opening.id IS NOT NULL AS had_opening,
                    coalesce(opening.stage, first.stage) AS base_stage,
                    coalesce(opening.expected_credit_loss, first.expected_credit_loss) AS base_ecl,
                    coalesce(opening.model_version, first.model_version) AS base_model,
                    CASE WHEN e.loan_id IS NULL THEN 0 ELSE coalesce(e.amount, last.expected_credit_loss) END
                        AS released,
                    e.loan_id IS NOT NULL AS ended
                FROM loan l
                JOIN LATERAL (
                    SELECT * FROM loan_provisioning p WHERE p.loan_id = l.id AND p.as_of <= :to
                    ORDER BY p.as_of DESC, p.created_at DESC, p.id DESC LIMIT 1
                ) last ON true
                LEFT JOIN LATERAL (
                    SELECT * FROM loan_provisioning p WHERE p.loan_id = l.id AND p.as_of < :from
                    ORDER BY p.as_of DESC, p.created_at DESC, p.id DESC LIMIT 1
                ) opening ON true
                LEFT JOIN LATERAL (
                    SELECT * FROM loan_provisioning p WHERE p.loan_id = l.id AND p.as_of BETWEEN :from AND :to
                    ORDER BY p.as_of, p.created_at, p.id LIMIT 1
                ) first ON true
                LEFT JOIN exits e ON e.loan_id = l.id AND e.ended_on <= :to
                WHERE e.loan_id IS NULL OR e.ended_on >= :from
            )
        """.trimIndent()

        /** Each loan adds two rows: what its opening stage loses and what its closing stage gains. */
        val LINES_SQL = """
            $BOOK_CTE
            SELECT CAST(b.currency AS text), CAST(m.stage AS text), sum(m.opening), sum(m.origination),
                sum(m.first_assessment), sum(m.credit_risk), sum(m.derecognition), sum(m.write_off), sum(m.closing)
            FROM book b CROSS JOIN LATERAL (VALUES
                (b.base_stage,
                    CASE WHEN b.had_opening THEN b.base_ecl ELSE 0 END,
                    CASE WHEN NOT b.had_opening AND b.disbursed_in_period THEN b.base_ecl ELSE 0 END,
                    CASE WHEN NOT b.had_opening AND NOT b.disbursed_in_period THEN b.base_ecl ELSE 0 END,
                    -b.base_ecl, 0, 0, 0),
                (b.stage, 0, 0, 0, b.ecl,
                    CASE WHEN b.status = 'WRITTEN_OFF' THEN 0 ELSE -b.released END,
                    CASE WHEN b.status = 'WRITTEN_OFF' THEN -b.released ELSE 0 END,
                    b.ecl - b.released)
            ) AS m(stage, opening, origination, first_assessment, credit_risk, derecognition, write_off, closing)
            GROUP BY 1, 2 ORDER BY 1, 2
        """.trimIndent()

        /** Assessed on the closing day itself, so a loan that left without an allowance is not a transfer. */
        val TRANSFERS_SQL = """
            $BOOK_CTE
            SELECT CAST(currency AS text), CAST(base_stage AS text), CAST(stage AS text), count(*),
                sum(outstanding_balance)
            FROM book WHERE base_stage <> stage AND as_of = :to AND NOT ended
            GROUP BY 1, 2, 3 ORDER BY 1, 2, 3
        """.trimIndent()

        /** A loan closed since is on the book at the closing day only when a later assessment proves it. */
        val COUNTS_SQL = """
            $BOOK_CTE
            SELECT
                (SELECT count(*) FROM loan l
                 WHERE l.disbursed_at < :endOfPeriod
                   AND (l.status NOT IN ('CLOSED', 'WRITTEN_OFF', 'UNWOUND', 'SETTLED', 'WITHDRAWN')
                     OR EXISTS (SELECT 1 FROM loan_provisioning n WHERE n.loan_id = l.id AND n.as_of > :to))
                   AND NOT EXISTS (SELECT 1 FROM loan_provisioning p WHERE p.loan_id = l.id AND p.as_of = :to)),
                (SELECT count(*) FROM book b
                 WHERE b.status IN ('CLOSED', 'WRITTEN_OFF', 'UNWOUND', 'SETTLED') AND b.ecl > 0
                   AND NOT EXISTS (SELECT 1 FROM exits e WHERE e.loan_id = b.id)),
                (SELECT count(DISTINCT m.loan_id) FROM loan_forbearance_measure m JOIN book b ON b.id = m.loan_id
                 WHERE m.granted_on BETWEEN :from AND :to),
                (SELECT count(*) FROM book WHERE base_model <> model_version),
                (SELECT count(*) FROM book WHERE model_version LIKE 'noop-%' OR model_version = 'unknown')
        """.trimIndent()
    }
}
