// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.persistence

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.persistence.outbox.OutboxStatus
import com.openbank.statement.domain.model.PeriodCloseStatus
import com.openbank.statement.domain.model.StatementPeriod
import com.openbank.statement.infrastructure.persistence.entity.StatementOutboxEntity
import com.openbank.statement.infrastructure.persistence.entity.StatementPeriodEntity
import com.openbank.statement.infrastructure.persistence.mapper.StatementMapper
import com.openbank.statement.infrastructure.persistence.repository.StatementOutboxImpl
import com.openbank.statement.infrastructure.persistence.repository.StatementPeriodRepositoryImpl
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.hibernate.reactive.mutiny.Mutiny
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.function.Function

/** The write paths production uses; each one must store the producer's time, not the insert time. */
class StatementOutboxCreationTimeTest {

    private val created = Instant.parse("2026-02-01T02:30:00Z")
    private val message = OutboxMessage(
        aggregateId = UUID.randomUUID(),
        eventType = "account.statement.period.closed.v1",
        payload = """{"period":"2026-01"}""",
        synthetic = true,
        createdAt = created,
    )
    private val persisted = mutableListOf<Any>()
    private val session = mockk<Mutiny.Session> {
        every { persist(any<Any>()) } answers {
            persisted += firstArg<Any>()
            Uni.createFrom().voidItem()
        }
        every { flush() } answers { Uni.createFrom().voidItem() }
    }
    private val sessionFactory = mockk<Mutiny.SessionFactory> {
        every { withTransaction(any<Function<Mutiny.Session, Uni<Any?>>>()) } answers {
            firstArg<Function<Mutiny.Session, Uni<Any?>>>().apply(session)
        }
    }
    private val periods = StatementPeriodRepositoryImpl(sessionFactory, StatementMapper())

    @Test
    fun `a period close stores the message's creation time`() {
        periods.saveWithOutbox(period(), message).await().indefinitely()

        assertStoredFromMessage()
    }

    @Test
    fun `a restatement stores the message's creation time`() {
        val prior = StatementPeriodEntity()
        every { session.find(StatementPeriodEntity::class.java, any<Any>()) } answers { Uni.createFrom().item(prior) }

        periods.supersedeAndReplace(UUID.randomUUID(), period(), message).await().indefinitely()

        assertThat(prior.status).isEqualTo(PeriodCloseStatus.SUPERSEDED)
        assertStoredFromMessage()
    }

    @Test
    fun `an appended event stores the message's creation time`() {
        StatementOutboxImpl(sessionFactory).append(message).await().indefinitely()

        assertStoredFromMessage()
    }

    private fun assertStoredFromMessage() {
        val row = persisted.filterIsInstance<StatementOutboxEntity>().single()
        assertThat(row.createdAt).isEqualTo(created)
        assertThat(row.updatedAt).isEqualTo(created)
        assertThat(row.eventId).isEqualTo(message.eventId)
        assertThat(row.aggregateId).isEqualTo(message.aggregateId)
        assertThat(row.eventType).isEqualTo(message.eventType)
        assertThat(row.payload).isEqualTo(message.payload)
        assertThat(row.synthetic).isTrue()
        assertThat(row.status).isEqualTo(OutboxStatus.PENDING.name)
        assertThat(row.attemptCount).isZero()
    }

    private fun period() = StatementPeriod(
        id = UUID.randomUUID(),
        accountId = UUID.randomUUID(),
        pocketCurrency = "CZK",
        periodFrom = LocalDate.parse("2026-01-01"),
        periodTo = LocalDate.parse("2026-01-31"),
        legalSequenceNumber = 1,
        electronicSequenceNumber = 1,
        openingBalance = BigDecimal("1000.00"),
        closingBalance = BigDecimal("1100.00"),
        entryCount = 1,
        closedAt = created,
        status = PeriodCloseStatus.CLOSED,
    )
}
