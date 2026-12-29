// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.persistence

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.statement.infrastructure.persistence.entity.StatementOutboxEntity
import com.openbank.statement.infrastructure.persistence.repository.StatementOutboxRepositoryImpl
import io.mockk.every
import io.mockk.slot
import io.mockk.spyk
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class StatementOutboxRepositoryImplTest {

    @Test
    fun `a row keeps the creation time of its message, not the time it is inserted`() {
        val created = Instant.parse("2026-11-01T02:30:00Z")
        val insertedLater = Clock.fixed(created.plusSeconds(3_600), ZoneOffset.UTC)
        val repository = spyk(StatementOutboxRepositoryImpl(insertedLater))
        val row = slot<StatementOutboxEntity>()
        every { repository.persist(capture(row)) } answers { Uni.createFrom().item(row.captured) }

        repository.persistInTransaction(
            OutboxMessage(
                aggregateId = UUID.randomUUID(),
                eventType = "account.statement.period.closed.v1",
                payload = "{}",
                createdAt = created,
            ),
        ).await().indefinitely()

        assertThat(row.captured.createdAt).isEqualTo(created)
        assertThat(row.captured.updatedAt).isEqualTo(created)
    }
}
