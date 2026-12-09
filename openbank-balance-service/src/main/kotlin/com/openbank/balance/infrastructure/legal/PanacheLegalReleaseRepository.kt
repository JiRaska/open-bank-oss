// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.legal

import com.openbank.balance.application.port.out.LegalReleaseRepository
import com.openbank.balance.application.port.out.VoidOutcome
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Maker-checker release of a PERMITTED legal disbursement; the V18 trigger guards every step. */
@ApplicationScoped
class PanacheLegalReleaseRepository : LegalReleaseRepository {
    override suspend fun requestVoid(transactionId: UUID, operator: String, now: Instant): VoidOutcome =
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(
                    "UPDATE balance_legal_disbursement SET void_requested_by = :op, updated_at = now() " +
                        "WHERE transaction_id = :t AND status = 'PERMITTED' AND void_requested_by IS NULL AND " +
                        "permit_expires_at < :now",
                ).setParameter("op", operator).setParameter("t", transactionId)
                    .setParameter("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC)).executeUpdate()
                    .map { if (it == 1) VoidOutcome.REQUESTED else VoidOutcome.NOT_ELIGIBLE }
            }
        }.awaitSuspending()

    override suspend fun voidRequester(transactionId: UUID): String? = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createNativeQuery<Any>(
                "SELECT void_requested_by FROM balance_legal_disbursement WHERE transaction_id = :t",
            ).setParameter("t", transactionId).resultList.map { rows -> rows.firstOrNull() as? String }
        }
    }.awaitSuspending()

    override suspend fun approveVoid(transactionId: UUID, operator: String, now: Instant): VoidOutcome =
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(
                    "SELECT void_requested_by FROM balance_legal_disbursement WHERE transaction_id = :t AND status = " +
                        "'PERMITTED' " +
                        "AND void_requested_by IS NOT NULL AND permit_expires_at < :now FOR UPDATE",
                ).setParameter("t", transactionId).setParameter("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .resultList.flatMap { rows ->
                        val maker = rows.firstOrNull() as? String
                        when {
                            maker == null -> Uni.createFrom().item(VoidOutcome.NOT_ELIGIBLE)
                            maker == operator -> Uni.createFrom().item(VoidOutcome.SAME_OPERATOR)
                            else -> s.createNativeQuery<Any>(
                                "UPDATE balance_legal_disbursement SET status = 'VOID', void_approved_by = :op, " +
                                    "updated_at = now() WHERE transaction_id = :t",
                            ).setParameter("op", operator).setParameter("t", transactionId).executeUpdate()
                                .replaceWith(VoidOutcome.VOIDED)
                        }
                    }
            }
        }.awaitSuspending()
}
