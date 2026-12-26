// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.persistence.repository

import com.openbank.sepainstant.application.port.out.SctInstPaymentRepository
import com.openbank.sepainstant.application.port.out.SctInstSchemeClaimRepository
import com.openbank.sepainstant.domain.model.SctInstPayment
import com.openbank.sepainstant.infrastructure.persistence.mapper.SctInstMapper
import io.quarkus.hibernate.reactive.panache.common.WithTransaction
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

@ApplicationScoped
class SctInstSchemeClaimRepositoryImpl @Inject constructor(
    private val sf: Mutiny.SessionFactory,
    private val mapper: SctInstMapper,
    private val clock: Clock,
    private val payments: SctInstPaymentRepository,
) : SctInstSchemeClaimRepository {

    override fun reserveForScheme(payment: SctInstPayment): Uni<SctInstPayment> {
        val entity = mapper.toEntity(payment)
        return sf.withTransaction { s -> s.persist(entity).map { mapper.toDomain(entity) } }
            .onFailure().recoverWithUni { failure ->
                if (!isUniqueViolation(failure)) {
                    Uni.createFrom().failure(failure)
                } else {
                    payments.findByIdempotencyKey(payment.idempotencyKey).flatMap { existing ->
                        if (existing == null) {
                            Uni.createFrom().failure(failure)
                        } else {
                            Uni.createFrom().item(existing)
                        }
                    }
                }
            }
    }

    @WithTransaction
    override fun claimSchemeDispatch(paymentId: UUID, dispatchedAt: OffsetDateTime): Uni<Boolean> =
        sf.withTransaction { session ->
            session.createMutationQuery(
                "UPDATE SctInstPaymentEntity SET schemeDispatchedAt = :at, updatedAt = :now " +
                    "WHERE paymentId = :id AND schemeDispatchedAt IS NULL AND schemeCleared = true " +
                    "AND status = 'PENDING'",
            )
                .setParameter("at", dispatchedAt)
                .setParameter("now", OffsetDateTime.now(clock))
                .setParameter("id", paymentId)
                .executeUpdate()
        }.map { it == 1 }

    @WithTransaction
    override fun clearSchemeDispatch(paymentId: UUID): Uni<Void> = sf.withTransaction { session ->
        session.createMutationQuery(
            "UPDATE SctInstPaymentEntity SET schemeDispatchedAt = null, updatedAt = :now " +
                "WHERE paymentId = :id AND status = 'PENDING'",
        )
            .setParameter("now", OffsetDateTime.now(clock))
            .setParameter("id", paymentId)
            .executeUpdate()
    }.replaceWithVoid()

    private fun isUniqueViolation(failure: Throwable): Boolean {
        var cause: Throwable? = failure
        val seen = mutableSetOf<Throwable>()
        while (cause != null && seen.add(cause)) {
            if (cause is org.hibernate.exception.ConstraintViolationException) return true
            val message = cause.message.orEmpty()
            if (message.contains("duplicate key", ignoreCase = true) ||
                message.contains("23505")
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }
}
