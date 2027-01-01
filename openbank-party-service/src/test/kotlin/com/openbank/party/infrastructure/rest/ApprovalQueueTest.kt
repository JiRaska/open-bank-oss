// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.PendingApproval
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime

class ApprovalQueueTest {

    private fun pending(id: String) = PendingApproval(
        id = id,
        action = id,
        resourceId = null,
        makerId = "maker",
        status = ApprovalStatus.PENDING,
        createdAt = OffsetDateTime.parse("2026-12-01T10:00:00Z"),
    )

    private val store = mockk<ApprovalStore> {
        coEvery { find(any()) } answers { pending(firstArg()) }
        coEvery { decide(any(), any(), any()) } answers { pending(firstArg()) }
        coEvery { decideByPerson(any(), any(), any(), any()) } answers { pending(firstArg()) }
        coEvery { decideByPersonInRoles(any(), any(), any(), any(), any()) } answers { pending(firstArg()) }
        coEvery { markExecuted(any()) } answers { pending(firstArg()) }
    }
    private val queue = ApprovalQueue(store) { it.action == "mine" }

    @Test
    fun `every way to reach one approval stops at the queue's own`(): Unit = runBlocking {
        val calls = listOf<suspend (String) -> PendingApproval?>(
            { queue.find(it) },
            { queue.decide(it, "checker", true) },
            { queue.decideByPerson(it, "checker", "EMP-2", true) },
            { queue.decideByPersonInRoles(it, "checker", "EMP-2", setOf("ROLE_ADMIN"), true) },
            { queue.markExecuted(it) },
        )
        calls.forEach { call ->
            assertThat(call("mine")?.id).isEqualTo("mine")
            assertThat(call("other")).isNull()
        }
        coVerify(exactly = 0) { store.decide("other", any(), any()) }
        coVerify(exactly = 0) { store.decideByPerson("other", any(), any(), any()) }
        coVerify(exactly = 0) { store.decideByPersonInRoles("other", any(), any(), any(), any()) }
        coVerify(exactly = 0) { store.markExecuted("other") }
    }

    @Test
    fun `a queue with decider roles records them, and reads them only at the decision`(): Unit = runBlocking {
        var roles = emptySet<String>()
        val withRoles = ApprovalQueue(store, { roles }) { it.action == "mine" }
        roles = setOf("ROLE_DPO")

        withRoles.decideByPerson("mine", "checker", "EMP-2", true)
        assertThat(withRoles.decideByPerson("other", "checker", "EMP-2", true)).isNull()

        coVerify(exactly = 1) { store.decideByPersonInRoles("mine", "checker", "EMP-2", setOf("ROLE_DPO"), true) }
        coVerify(exactly = 0) { store.decideByPersonInRoles("other", any(), any(), any(), any()) }
        coVerify(exactly = 0) { store.decideByPerson(any(), any(), any(), any()) }
    }

    @Test
    fun `a queue creates nothing`() {
        assertThatThrownBy { runBlocking { queue.create("mine", null, "maker") } }
            .isInstanceOf(UnsupportedOperationException::class.java)
        assertThatThrownBy { runBlocking { queue.createByPerson("mine", null, "maker", "EMP-1") } }
            .isInstanceOf(UnsupportedOperationException::class.java)
    }

    /** A port method with a default body compiles without an override, so the compiler alone does not notice it. */
    @Test
    fun `the queue handles every member of the port itself`() {
        fun signatures(type: Class<*>) = type.declaredMethods
            .filter { !it.isSynthetic && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { method -> method.name to method.parameterTypes.toList() }
        assertThat(signatures(ApprovalStore::class.java)).isNotEmpty()
        assertThat(signatures(ApprovalQueue::class.java)).containsAll(signatures(ApprovalStore::class.java))
        val source = java.io.File("src/main/kotlin/com/openbank/party/infrastructure/rest/ApprovalQueue.kt").readText()
        assertThat(
            signatures(ApprovalStore::class.java).map { it.first }.distinct().filter {
                it !=
                    "getMaxSummaryLength"
            },
        )
            .allSatisfy { assertThat(source).contains("override suspend fun $it(") }
    }
}
