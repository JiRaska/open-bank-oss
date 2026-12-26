// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.persistence.repository

import com.openbank.dispute.application.port.out.RefundDeadlineRepository
import com.openbank.dispute.domain.model.DisputeType
import com.openbank.dispute.domain.model.RefundStatus
import com.openbank.dispute.infrastructure.persistence.entity.DisputeEntity
import com.openbank.dispute.infrastructure.persistence.mapper.DisputeMapper
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.LockModeType
import org.hibernate.reactive.mutiny.Mutiny
import java.time.LocalDate

@ApplicationScoped
class RefundDeadlineRepositoryImpl(private val sf: Mutiny.SessionFactory, private val mapper: DisputeMapper) :
    RefundDeadlineRepository {

    override fun countOverdue(today: LocalDate): Uni<Long> = countOpen("d.refundDueDate < :day", today)

    override fun countDueOn(today: LocalDate): Uni<Long> = countOpen("d.refundDueDate = :day", today)

    override fun startMissing(limit: Int): Uni<Int> = sf.withTransaction { s ->
        s.createQuery(
            "FROM DisputeEntity WHERE disputeType = :type AND refundStatus IS NULL ORDER BY filingDate, id",
            DisputeEntity::class.java,
        ).setParameter("type", DisputeType.UNAUTHORIZED)
            .setMaxResults(limit)
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .resultList
            .map { found ->
                // The mapper supplies the refund an earlier dispute should have; this stores it.
                found.forEach { mapper.applyRefund(it, mapper.toDomain(it).refund) }
                found.size
            }
    }

    private fun countOpen(day: String, value: LocalDate): Uni<Long> = sf.withSession { s ->
        s.createQuery(
            "SELECT count(d) FROM DisputeEntity d WHERE d.refundStatus IN :open AND $day",
            Long::class.javaObjectType,
        ).setParameter("open", RefundStatus.OPEN.map { it.name }).setParameter("day", value).singleResult
    }
}
