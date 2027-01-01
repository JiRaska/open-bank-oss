// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.infrastructure.persistence

import com.openbank.anacredit.application.port.out.LoanExposureCaptureRepository
import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.anacredit.domain.model.LoanExposure
import com.openbank.anacredit.domain.model.LoanExposureCapture
import com.openbank.libs.domain.identifiers.Ids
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

    override suspend fun save(capture: LoanExposureCapture) {
        val header = LoanExposureCaptureEntity().apply {
            id = capture.id
            referenceDate = capture.referenceDate
            capturedAt = capture.capturedAt
            loanBookCount = capture.loanBookCount
        }
        val rows = capture.exposures.map { toEntity(capture.id, it) }
        // The header is flushed first: the rows refer to it, and they are not mapped as its children.
        sf.withTransaction { s ->
            val headerStored = s.persist(header).chain { _ -> s.flush() }
            rows.fold(headerStored) { stored, row -> stored.chain { _ -> s.persist(row) } }
        }.awaitSuspending()
    }

    override suspend fun findLatest(referenceDate: LocalDate): LoanExposureCapture? = sf.withSession { s ->
        s.createQuery(
            "FROM LoanExposureCaptureEntity WHERE referenceDate = :date ORDER BY capturedAt DESC, id DESC",
            LoanExposureCaptureEntity::class.java,
        ).setParameter("date", referenceDate).setMaxResults(1).resultList.flatMap { found ->
            found.firstOrNull()?.let { withExposures(s, it) } ?: Uni.createFrom().nullItem()
        }
    }.awaitSuspending()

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
    )
}
