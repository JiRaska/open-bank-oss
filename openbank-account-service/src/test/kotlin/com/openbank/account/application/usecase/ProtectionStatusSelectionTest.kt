// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.ProtectionCandidate
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus.ESTABLISHED
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus.READY
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus.WITHDRAWN
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class ProtectionStatusSelectionTest {
    private val party = UUID.randomUUID()
    private val t0 = Instant.parse("2026-12-01T00:00:00Z")

    private fun c(status: ProtectedAccountRequestStatus, ageDays: Long, account: UUID? = null) = ProtectionCandidate(
        UUID.randomUUID(),
        party,
        status,
        account,
        account?.let { LocalDate.of(2026, 12, 1) },
        t0.minusSeconds(
            ageDays * 86400,
        ),
    )

    @Test
    fun `established wins over a newer pending request`() {
        val acc = UUID.randomUUID()
        val est = c(ESTABLISHED, 10, acc)
        val s = ProtectedAccountStatusService.selectForParty(listOf(c(READY, 1), est))
        assertThat(s.protected).isTrue()
        assertThat(s.requestId).isEqualTo(est.requestId)
        assertThat(s.designatedAccountId).isEqualTo(acc)
    }

    @Test
    fun `pending is reported but not protected, withdrawn alone is nothing`() {
        val s = ProtectedAccountStatusService.selectForParty(listOf(c(WITHDRAWN, 1), c(READY, 2)))
        assertThat(s.protected).isFalse()
        assertThat(s.status).isEqualTo(READY)
        assertThat(s.designatedAccountId).isNull()
        val none = ProtectedAccountStatusService.selectForParty(listOf(c(WITHDRAWN, 1)))
        assertThat(none.protected).isFalse()
        assertThat(none.requestId).isNull()
    }

    @Test
    fun `a pending withdrawal is reported for the request shown, not for another one`() {
        val shown = c(READY, 1).copy(withdrawalPending = true)
        assertThat(ProtectedAccountStatusService.selectForParty(listOf(shown, c(READY, 2))).withdrawalPending).isTrue()

        val established = c(ESTABLISHED, 3, UUID.randomUUID())
        assertThat(ProtectedAccountStatusService.selectForParty(listOf(shown, established)).withdrawalPending).isFalse()
    }

    @Test
    fun `a request in progress is reported even when an established one is shown`() {
        val established = c(ESTABLISHED, 10, UUID.randomUUID())
        val withdrawn = c(WITHDRAWN, 5)
        fun inProgress(vararg list: ProtectionCandidate) =
            ProtectedAccountStatusService.selectForParty(list.toList()).requestInProgress

        (ProtectedAccountRequestStatus.entries - ESTABLISHED - WITHDRAWN).forEach {
            assertThat(inProgress(c(it, 1))).describedAs(it.name).isTrue()
            assertThat(inProgress(established, withdrawn, c(it, 1))).describedAs(it.name).isTrue()
        }
        assertThat(inProgress(established, withdrawn)).isFalse()
        assertThat(inProgress()).isFalse()
    }

    @Test
    fun `account read reports only the request designating that account`() {
        val acc = UUID.randomUUID()
        val list = listOf(c(ESTABLISHED, 3, acc))
        assertThat(ProtectedAccountStatusService.selectForAccount(acc, list).protected).isTrue()
        assertThat(ProtectedAccountStatusService.selectForAccount(UUID.randomUUID(), list).requestId).isNull()
    }

    @Test
    fun `account read applies the same priority as the party read`() {
        val acc = UUID.randomUUID()
        val est = c(ESTABLISHED, 10, acc)
        val newestPending = c(READY, 2, acc)
        val olderPending = c(READY, 5, acc)
        val withdrawn = c(WITHDRAWN, 1, acc)

        // established wins whatever comes first in the list
        val protected = ProtectedAccountStatusService.selectForAccount(acc, listOf(withdrawn, newestPending, est))
        assertThat(protected.protected).isTrue()
        assertThat(protected.requestId).isEqualTo(est.requestId)

        // otherwise the newest in progress, not the first listed
        val pending = ProtectedAccountStatusService.selectForAccount(
            acc,
            listOf(withdrawn, olderPending, newestPending),
        )
        assertThat(pending.protected).isFalse()
        assertThat(pending.requestId).isEqualTo(newestPending.requestId)

        // withdrawn alone is nothing to show
        val none = ProtectedAccountStatusService.selectForAccount(acc, listOf(withdrawn))
        assertThat(none.requestId).isNull()
        assertThat(none.status).isNull()
    }
}
