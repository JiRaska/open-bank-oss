// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.persistence.repository

import com.openbank.sepa.application.port.out.SepaPaymentOutboxMessage
import com.openbank.sepa.application.port.out.SepaSchemeDispatchPort
import com.openbank.sepa.application.port.out.SepaSchemeDispatchQuery
import com.openbank.sepa.application.port.out.SepaSchemeDispatchSnapshot
import com.openbank.sepa.domain.model.SchemeVerdict
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaSchemeDispatch
import com.openbank.sepa.infrastructure.persistence.entity.SepaPaymentEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.util.UUID

@ApplicationScoped
class SepaSchemeDispatchRepositoryImpl(private val outbox: SepaPaymentOutboxRepositoryImpl) :
    SepaSchemeDispatchPort,
    SepaSchemeDispatchQuery,
    PanacheRepository<SepaPaymentEntity> {

    override suspend fun find(paymentId: UUID): SepaSchemeDispatch? =
        Panache.withSession { find("paymentId", paymentId).firstResult() }.awaitSuspending()?.schemeDispatch()

    // One statement: the predicate is the guard. A lifecycle write holds this row's lock, so the claim
    // waits for it and is then judged against the committed status.
    override suspend fun claim(paymentId: UUID, claimedAt: Instant): Boolean = Panache.withTransaction {
        update(
            "schemeDispatchedAt = ?1 where paymentId = ?2 and status = ?3 " +
                "and schemeDispatchedAt is null and schemeDispatchTracked = true",
            claimedAt,
            paymentId,
            SepaPaymentStatus.VALIDATED.name,
        )
    }.awaitSuspending() == 1

    override suspend fun release(paymentId: UUID, claimedAt: Instant): Boolean = Panache.withTransaction {
        update(
            "schemeDispatchedAt = null where paymentId = ?1 and status = ?2 " +
                "and schemeDispatchedAt = ?3 and schemeVerdict is null",
            paymentId,
            SepaPaymentStatus.VALIDATED.name,
            claimedAt,
        )
    }.awaitSuspending() == 1

    override suspend fun recordVerdict(
        paymentId: UUID,
        claimedAt: Instant,
        verdict: SchemeVerdict,
        reasonCode: String?,
    ): Boolean = Panache.withTransaction {
        update(
            "schemeVerdict = ?1, schemeReasonCode = ?2 where paymentId = ?3 " +
                "and schemeDispatchedAt = ?4 and schemeVerdict is null",
            verdict.name,
            reasonCode?.take(MAX_REASON_CODE),
            paymentId,
            claimedAt,
        )
    }.awaitSuspending() == 1

    override suspend fun rejectByScheme(payment: SepaPayment, outbox: SepaPaymentOutboxMessage): SepaPayment =
        updateWithMessages(payment, listOf(outbox), this.outbox, schemeAnswer = SchemeVerdict.REJECTED)

    override suspend fun snapshot(overdueBefore: Instant): SepaSchemeDispatchSnapshot = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createQuery(
                "select new com.openbank.sepa.application.port.out.SepaSchemeDispatchSnapshot(" +
                    "min(p.schemeDispatchedAt), " +
                    "min(case when p.schemeDispatchedAt is null and p.schemeDispatchTracked is not true " +
                    "then p.updatedAt else null end), " +
                    "min(case when p.schemeDispatchedAt is null and p.schemeDispatchTracked = true " +
                    "then p.updatedAt else null end), " +
                    "count(case when p.schemeDispatchedAt < :overdueBefore then p.id else null end), " +
                    "count(case when p.schemeDispatchedAt is null and p.schemeDispatchTracked is not true " +
                    "then p.id else null end), " +
                    "count(case when p.schemeDispatchedAt is null and p.schemeDispatchTracked = true " +
                    "then p.id else null end)) " +
                    "from SepaPaymentEntity p where p.status = 'VALIDATED'",
                SepaSchemeDispatchSnapshot::class.java,
            ).setParameter("overdueBefore", overdueBefore).singleResult
        }
    }.awaitSuspending()
}

/** Width of scheme_reason_code. The code is the scheme's own text and is not length-checked on reading. */
private const val MAX_REASON_CODE = 35

internal fun SepaPaymentEntity.schemeDispatch() = SepaSchemeDispatch(
    tracked = schemeDispatchTracked == true,
    claimedAt = schemeDispatchedAt,
    verdict = schemeVerdict?.let(SchemeVerdict::valueOf),
    reasonCode = schemeReasonCode,
)

/** Only invoked under the lifecycle write's row lock and revision check, before the status changes. */
internal fun SepaPaymentEntity.applySchemeDispatch(next: SepaPayment, answer: SchemeVerdict?) {
    val from = SepaPaymentStatus.valueOf(status)
    schemeDispatch().validateTransition(from, next.status, answer)
    // Nothing submits a payment before it is VALIDATED, so this release knows it was not sent yet.
    val beforeScheme = from == SepaPaymentStatus.RECEIVED || from == SepaPaymentStatus.HELD
    if (beforeScheme && next.status == SepaPaymentStatus.VALIDATED) {
        schemeDispatchTracked = true
    }
    if (answer != null && schemeDispatchedAt != null) schemeVerdict = answer.name
}
