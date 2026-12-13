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
    fun `account read reports only the request designating that account`() {
        val acc = UUID.randomUUID()
        val list = listOf(c(ESTABLISHED, 3, acc))
        assertThat(ProtectedAccountStatusService.selectForAccount(acc, list).protected).isTrue()
        assertThat(ProtectedAccountStatusService.selectForAccount(UUID.randomUUID(), list).requestId).isNull()
    }
}
