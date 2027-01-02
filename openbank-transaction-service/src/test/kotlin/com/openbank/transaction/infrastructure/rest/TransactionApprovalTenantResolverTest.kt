// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.rest

import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime

class TransactionApprovalTenantResolverTest {
    private val store = mockk<ApprovalStore>()
    private val resolver = TransactionApprovalTenantResolver(store)
    private val pending = PendingApproval(
        id = "review-1",
        action = "transaction.reverse",
        resourceId = "transaction-1",
        makerId = "staff-1",
        makerActorKind = MakerActorKind.HUMAN,
        makerPersonId = "person-1",
        status = ApprovalStatus.PENDING,
        createdAt = OffsetDateTime.parse("2026-12-01T10:00:00Z"),
        tenant = "bank-a",
    )

    @Test
    fun `only the persisted reversal supplies a tenant for its decision`(): Unit = runBlocking {
        coEvery { store.find(pending.id) } returns pending
        assertThat(resolver.resolve("transaction.approval.decide", pending.id)).isEqualTo("bank-a")
        coVerify(exactly = 1) { store.find(pending.id) }
    }

    @Test
    fun `read reverse and foreign actions never consult the proposal`(): Unit = runBlocking {
        for (verb in listOf("transaction.approval.read", "transaction.reverse", "account.approval.decide")) {
            assertThat(resolver.resolve(verb, pending.id)).isNull()
        }
        assertThat(resolver.resolve("transaction.approval.decide", " ")).isNull()
        coVerify(exactly = 0) { store.find(any()) }
    }

    @Test
    fun `missing foreign machine malformed and terminal proposals never establish ownership`(): Unit = runBlocking {
        val rejected = listOf(
            null,
            pending.copy(id = "other"),
            pending.copy(tenant = null),
            pending.copy(tenant = " "),
            pending.copy(resourceId = null),
            pending.copy(resourceId = ""),
            pending.copy(action = "ledger.reverse"),
            pending.copy(makerActorKind = MakerActorKind.SERVICE_ACCOUNT),
            pending.copy(makerActorKind = MakerActorKind.UNKNOWN),
            pending.copy(makerPersonId = null),
            pending.copy(makerId = ""),
            pending.copy(status = ApprovalStatus.EXECUTED),
            pending.copy(status = ApprovalStatus.APPROVED),
            pending.copy(status = ApprovalStatus.REJECTED),
        )
        for (entry in rejected) {
            coEvery { store.find(pending.id) } returns entry
            assertThat(resolver.resolve("transaction.approval.decide", pending.id)).isNull()
        }
    }
}
