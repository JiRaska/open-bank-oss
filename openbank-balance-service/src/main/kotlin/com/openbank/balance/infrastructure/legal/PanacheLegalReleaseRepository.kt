// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.legal

import com.openbank.balance.application.port.out.LegalOperator
import com.openbank.balance.application.port.out.LegalReleaseRepository
import com.openbank.balance.application.port.out.LegalReleaseRequest
import com.openbank.balance.application.port.out.VoidOutcome
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Maker-checker release of a PERMITTED legal disbursement; the V20 trigger guards every step. */
@ApplicationScoped
class PanacheLegalReleaseRepository : LegalReleaseRepository {
    override suspend fun requestVoid(transactionId: UUID, operator: LegalOperator, now: Instant): VoidOutcome =
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(
                    "UPDATE balance_legal_disbursement SET void_superseded_requested_by = void_requested_by, " +
                        "void_requested_by = :op, void_requested_by_sub = :sub, updated_at = now() " +
                        "WHERE transaction_id = :t AND status = 'PERMITTED' AND void_requested_by_sub IS NULL AND " +
                        "permit_expires_at < :now",
                ).setParameter("op", operator.username).setParameter("sub", operator.subject)
                    .setParameter("t", transactionId)
                    .setParameter("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC)).executeUpdate()
                    .map { if (it == 1) VoidOutcome.REQUESTED else VoidOutcome.NOT_ELIGIBLE }
            }
        }.awaitSuspending()

    override suspend fun voidRequest(transactionId: UUID): LegalReleaseRequest? = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createNativeQuery<Any>(
                "SELECT void_requested_by, void_requested_by_sub, void_superseded_requested_by " +
                    "FROM balance_legal_disbursement " +
                    "WHERE transaction_id = :t",
            ).setParameter("t", transactionId).resultList.map { rows -> pending(rows.firstOrNull()) }
        }
    }.awaitSuspending()

    override suspend fun approveVoid(transactionId: UUID, operator: LegalOperator, now: Instant): VoidOutcome =
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(
                    "SELECT void_requested_by, void_requested_by_sub, void_superseded_requested_by " +
                        "FROM balance_legal_disbursement " +
                        "WHERE transaction_id = :t AND status = 'PERMITTED' " +
                        "AND void_requested_by IS NOT NULL AND permit_expires_at < :now FOR UPDATE",
                ).setParameter("t", transactionId).setParameter("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .resultList.flatMap { rows ->
                        val request = pending(rows.firstOrNull())
                        when {
                            request == null -> Uni.createFrom().item(VoidOutcome.NOT_ELIGIBLE)

                            operator.subject == null || request.requestedBy(operator) ->
                                Uni.createFrom().item(VoidOutcome.SAME_OPERATOR)

                            request.maker.subject == null -> Uni.createFrom().item(VoidOutcome.NOT_ELIGIBLE)

                            else -> s.createNativeQuery<Any>(
                                "UPDATE balance_legal_disbursement SET status = 'VOID', void_approved_by = :op, " +
                                    "void_approved_by_sub = :sub, updated_at = now() WHERE transaction_id = :t",
                            ).setParameter("op", operator.username).setParameter("sub", operator.subject)
                                .setParameter("t", transactionId).executeUpdate()
                                .replaceWith(VoidOutcome.VOIDED)
                        }
                    }
            }
        }.awaitSuspending()

    /** The (username, subject, first username) row; null when nobody requested the release. */
    private fun pending(row: Any?): LegalReleaseRequest? = (row as? Array<*>)?.let { columns ->
        (columns[0] as? String)?.let {
            LegalReleaseRequest(LegalOperator(it, columns[1] as? String), columns[2] as? String)
        }
    }
}
