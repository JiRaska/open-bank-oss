// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.infrastructure.persistence

import com.openbank.anacredit.application.port.out.LoanExposureCaptureRepository
import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.anacredit.domain.model.LoanExposure
import com.openbank.anacredit.domain.model.LoanExposureCapture
import com.openbank.libs.domain.identifiers.Ids
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

@Entity
@Table(name = "loan_exposure_capture")
class LoanExposureCaptureEntity {
    @Id
    @Column(name = "id")
    lateinit var id: UUID

    @Column(name = "reference_date")
    lateinit var referenceDate: LocalDate

    @Column(name = "captured_at")
    lateinit var capturedAt: OffsetDateTime

    /** Set by the database in the order captures were stored, which two clocks could not guarantee. */
    @Column(name = "version", insertable = false, updatable = false)
    var version: Long = 0

    @Column(name = "loan_book_count")
    var loanBookCount: Int = 0
}

@Entity
@Table(name = "loan_exposure")
class LoanExposureEntity {
    @Id
    @Column(name = "id")
    lateinit var id: UUID

    @Column(name = "capture_id")
    lateinit var captureId: UUID

    @Column(name = "loan_id")
    lateinit var loanId: UUID

    @Column(name = "debtor_id")
    lateinit var debtorId: UUID

    @Column(name = "debtor_type")
    var debtorType: String? = null

    @Column(name = "currency")
    lateinit var currency: String

    @Column(name = "on_loan_book")
    var onLoanBook: Boolean = false

    @Column(name = "lifecycle_conflict")
    var lifecycleConflict: Boolean = false

    @Column(name = "rescheduled")
    var rescheduled: Boolean = false

    @Column(name = "outstanding_principal")
    var outstandingPrincipal: BigDecimal? = null

    @Column(name = "arrears_amount")
    var arrearsAmount: BigDecimal? = null

    @Column(name = "commitment_eur")
    var commitmentEur: BigDecimal? = null

    @Column(name = "defaulted")
    var defaulted: Boolean? = null

    @Column(name = "disbursed_on")
    var disbursedOn: LocalDate? = null
}

@ApplicationScoped
class LoanExposureCaptureStore(private val sf: Mutiny.SessionFactory) : LoanExposureCaptureRepository {

    /** The lock makes check and insert one step for two captures of a month, whichever pods run them. */
    override suspend fun saveUnlessComplete(capture: LoanExposureCapture): Boolean = sf.withTransaction { s ->
        s.createNativeQuery(LOCK_SQL, String::class.java)
            .setParameter("month", "anacredit-loan-capture:${capture.referenceDate}")
            .singleResult
            .chain { _ -> latest(s, capture.referenceDate) }
            .chain { stored ->
                if (stored?.complete == true) {
                    Uni.createFrom().item(false)
                } else {
                    insert(s, capture).replaceWith(true)
                }
            }
    }.awaitSuspending()

    private fun insert(s: Mutiny.Session, capture: LoanExposureCapture): Uni<*> {
        val header = LoanExposureCaptureEntity().apply {
            id = capture.id
            referenceDate = capture.referenceDate
            capturedAt = capture.capturedAt
            loanBookCount = capture.loanBookCount
        }
        // A book has thousands of loans: one round trip for each would take longer than a caller waits.
        s.setBatchSize(INSERT_BATCH)
        // The header is flushed first: the rows refer to it, and they are not mapped as its children.
        return s.persist(header).chain { _ -> s.flush() }.chain { _ ->
            Multi.createFrom().iterable(capture.exposures.map { toEntity(capture.id, it) })
                .onItem().transformToUniAndConcatenate { row -> s.persist(row).replaceWith(Unit) }
                .collect().last()
        }
    }

    override suspend fun findLatest(referenceDate: LocalDate): LoanExposureCapture? =
        sf.withSession { s -> latest(s, referenceDate) }.awaitSuspending()

    private fun latest(s: Mutiny.Session, referenceDate: LocalDate): Uni<LoanExposureCapture?> = s.createQuery(
        "FROM LoanExposureCaptureEntity WHERE referenceDate = :date ORDER BY version DESC",
        LoanExposureCaptureEntity::class.java,
    ).setParameter("date", referenceDate).setMaxResults(1).resultList.flatMap { found ->
        found.firstOrNull()?.let { withExposures(s, it) } ?: Uni.createFrom().nullItem()
    }

    private fun withExposures(s: Mutiny.Session, header: LoanExposureCaptureEntity): Uni<LoanExposureCapture?> =
        s.createQuery(
            "FROM LoanExposureEntity WHERE captureId = :capture ORDER BY loanId",
            LoanExposureEntity::class.java,
        ).setParameter("capture", header.id).resultList.map { rows ->
            LoanExposureCapture(
                id = header.id,
                referenceDate = header.referenceDate,
                capturedAt = header.capturedAt,
                loanBookCount = header.loanBookCount,
                exposures = rows.map(::toDomain),
            )
        }

    private fun toEntity(capture: UUID, loan: LoanExposure) = LoanExposureEntity().apply {
        id = Ids.newId()
        captureId = capture
        loanId = loan.loanId
        debtorId = loan.debtorId
        debtorType = loan.debtorType?.name
        currency = loan.currency
        onLoanBook = loan.onLoanBook
        lifecycleConflict = loan.lifecycleConflict
        rescheduled = loan.rescheduled
        outstandingPrincipal = loan.outstandingPrincipal
        arrearsAmount = loan.arrearsAmount
        commitmentEur = loan.commitmentEur
        defaulted = loan.defaulted
        disbursedOn = loan.disbursedOn
    }

    private fun toDomain(row: LoanExposureEntity) = LoanExposure(
        loanId = row.loanId,
        debtorId = row.debtorId,
        currency = row.currency,
        onLoanBook = row.onLoanBook,
        outstandingPrincipal = row.outstandingPrincipal,
        arrearsAmount = row.arrearsAmount,
        debtorType = row.debtorType?.let(CounterpartyType::valueOf),
        commitmentEur = row.commitmentEur,
        defaulted = row.defaulted,
        disbursedOn = row.disbursedOn,
        lifecycleConflict = row.lifecycleConflict,
        rescheduled = row.rescheduled,
    )

    private companion object {
        const val INSERT_BATCH = 500

        /** The function returns void, which the driver cannot read. */
        const val LOCK_SQL = "SELECT CAST(pg_advisory_xact_lock(hashtextextended(:month, 0)) AS text)"
    }
}
