// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.gdpr

import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hibernate.reactive.mutiny.Mutiny
import org.junit.jupiter.api.Test
import java.util.UUID

/** The order of the statements and what happens to the write. Each service proves the locking on a real database. */
class ErasedPartiesTest {
    private val first = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val second = UUID.fromString("00000000-0000-0000-0000-000000000002")
    private val statements = mutableListOf<Pair<String, Any?>>()
    private var written = 0

    @Test
    fun `an erasure takes the lock before it leaves the marker`() {
        ErasedParties.remember(session(), first).await().indefinitely()

        assertThat(statements.map { it.second }).containsExactly(first.toString(), first)
        assertThat(statements[0].first).contains("pg_advisory_xact_lock(", "'party-erasure:'")
        assertThat(statements[1].first).contains("INSERT INTO erased_parties", "ON CONFLICT DO NOTHING")
    }

    @Test
    fun `a write locks every party once and in one order before it reads the markers`() {
        ErasedParties.unlessErased(session(), listOf(second, first, second)) { write() }.await().indefinitely()

        assertThat(statements.map { it.second }).containsOnly("$first,$second").hasSize(2)
        assertThat(statements[0].first).contains("pg_advisory_xact_lock_shared(", "'party-erasure:'")
        assertThat(statements[1].first).contains("FROM erased_parties")
        assertThat(written).isEqualTo(1)
    }

    @Test
    fun `one erased party stops the whole write`() {
        val done = ErasedParties.unlessErased(session(erased = listOf(second)), listOf(first, second)) { write() }

        assertThat(done.await().indefinitely()).isFalse()
        assertThat(written).isZero()
    }

    @Test
    fun `a caller that needs the write gets an exception that does not name the party`() {
        val refused = ErasedParties.refuseErased(session(erased = listOf(first)), listOf(first)) { write() }

        assertThatThrownBy { refused.await().indefinitely() }
            .isInstanceOf(PartyErasedException::class.java)
            .hasMessageNotContaining(first.toString())
        assertThat(written).isZero()
    }

    @Test
    fun `a write without a party goes ahead and asks nothing`() {
        assertThat(ErasedParties.unlessErased(session(), emptyList()) { write() }.await().indefinitely()).isTrue()
        assertThat(statements).isEmpty()
        assertThat(written).isEqualTo(1)
    }

    private fun write(): Uni<Int> = Uni.createFrom().item { ++written }

    /** Records a statement when it runs, not when it is built. */
    private fun session(erased: List<UUID> = emptyList()): Mutiny.Session = mockk {
        every { createNativeQuery<Any>(any<String>()) } answers {
            val sql = firstArg<String>()
            mockk {
                every { setParameter(1, any<Any>()) } answers {
                    val value = secondArg<Any?>()
                    mockk { every { executeUpdate() } returns ran(sql, value, 1) }
                }
            }
        }
        every { createNativeQuery(any<String>(), String::class.java) } answers {
            val sql = firstArg<String>()
            mockk {
                every { setParameter(1, any<Any>()) } answers {
                    val value = secondArg<Any?>()
                    val markers = if ("FROM erased_parties" in sql) erased.map { it.toString() } else emptyList()
                    mockk {
                        every { singleResult } returns ran(sql, value, "")
                        every { resultList } returns ran(sql, value, markers)
                    }
                }
            }
        }
    }

    private fun <T : Any> ran(sql: String, value: Any?, result: T): Uni<T> = Uni.createFrom().item {
        statements += sql to value
        result
    }
}
