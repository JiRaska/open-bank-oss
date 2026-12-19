// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.application

import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

class AdminElevationAnchorServiceTest {
    private val watermarks = FakeAdminElevationWatermarks()
    private val persisted = mutableListOf<String>()
    private val service = AdminElevationAnchorService(
        watermarks,
        { payload, withinTransaction ->
            persisted += payload
            withinTransaction()
        },
    )

    @Test
    fun `first commitment advances the independent watermark and enters the audit chain`(): Unit = runBlocking {
        service.persist(commitment(1, GENESIS, "a".repeat(64)))

        assertThat(watermarks.head).isEqualTo(AdminElevationWatermark(1, "a".repeat(64)))
        assertThat(persisted).hasSize(1)
    }

    @Test
    fun `sequential append and exact redelivery are accepted`(): Unit = runBlocking {
        service.persist(commitment(1, GENESIS, "a".repeat(64)))
        val second = commitment(2, "a".repeat(64), "b".repeat(64))
        service.persist(second)
        service.persist(second)

        assertThat(watermarks.head).isEqualTo(AdminElevationWatermark(2, "b".repeat(64)))
        assertThat(persisted).hasSize(3)
    }

    @Test
    fun `gap fork and rollback never replace the watermark`(): Unit = runBlocking {
        service.persist(commitment(1, GENESIS, "a".repeat(64)))

        assertThatThrownBy { runBlocking { service.persist(commitment(3, "a".repeat(64), "c".repeat(64))) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { runBlocking { service.persist(commitment(2, "z".repeat(64), "b".repeat(64))) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { runBlocking { service.persist(commitment(1, GENESIS, "z".repeat(64))) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(watermarks.head).isEqualTo(AdminElevationWatermark(1, "a".repeat(64)))
    }

    @Test
    fun `only the strict legal process envelope is accepted`(): Unit = runBlocking {
        assertThatThrownBy {
            runBlocking { service.persist(commitment(1, GENESIS, "a".repeat(64), producer = "other")) }
        }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { runBlocking { service.persist(commitment(0, GENESIS, "a".repeat(64))) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { runBlocking { service.persist(commitment(1, GENESIS, "not-a-hash")) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(persisted).isEmpty()
    }

    private fun commitment(seq: Long, previous: String, hash: String, producer: String = "legal-process-service") =
        """{"eventId":"${UUID.randomUUID()}","schemaVersion":1,"eventType":"ADMIN_ELEVATION_AUDIT_COMMITTED",""" +
            """"aggregateType":"LEGAL_ADMIN_ELEVATION","aggregateId":"${UUID.randomUUID()}",""" +
            """"actorId":"admin","actorType":"HUMAN",""" +
            """"sourceService":"$producer","producer":"$producer","occurredAt":"2026-01-01T00:00:00Z",""" +
            """"seq":$seq,"prevHash":"$previous","hash":"$hash","operation":"REQUESTED"}"""

    private class FakeAdminElevationWatermarks : AdminElevationWatermarkStore {
        var head: AdminElevationWatermark? = null

        override suspend fun head(producer: String): AdminElevationWatermark? = head

        override suspend fun advance(commitment: AdminElevationCommitment) {
            val current = head
            if (current != null && current.seq == commitment.seq && current.hash == commitment.hash) return
            val expectedSeq = (current?.seq ?: 0) + 1
            val expectedPrevious = current?.hash ?: GENESIS
            require(commitment.seq == expectedSeq && commitment.previousHash == expectedPrevious) {
                "Admin elevation commitment is not the exact next chain link"
            }
            head = AdminElevationWatermark(commitment.seq, commitment.hash)
        }
    }

    private companion object {
        const val GENESIS = "0000000000000000000000000000000000000000000000000000000000000000"
    }
}
