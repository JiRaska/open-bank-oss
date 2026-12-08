// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class DelegationValidationBoundaryEvidenceTest {
    private val now = OffsetDateTime.of(2026, 11, 29, 12, 0, 0, 0, ZoneOffset.UTC)
    private val ownerId = UUID.fromString("00000000-0000-0000-0000-000000000751")

    private fun preset(
        name: String = "Account reader",
        description: String = "Read account balances",
        capabilities: Set<DelegationCapability> = setOf(DelegationCapability.ACCOUNT_READ_BALANCES),
    ) = DelegationRolePreset(
        id = UUID.fromString("00000000-0000-0000-0000-000000000752"),
        name = name,
        description = description,
        resourceType = DelegationResourceType.ACCOUNT,
        capabilities = capabilities,
        createdAt = now,
        updatedAt = now,
    )

    private fun portfolio(
        name: String = "Operating accounts",
        accountIds: Set<UUID> = setOf(UUID.fromString("00000000-0000-0000-0000-000000000753")),
    ) = DelegationPortfolio(
        ownerPartyId = ownerId,
        name = name,
        accountIds = accountIds,
        createdAt = now,
        updatedAt = now,
    )

    private fun group(
        name: String = "Approvers",
        members: Set<UUID> = setOf(UUID.fromString("00000000-0000-0000-0000-000000000754")),
        threshold: Int = 1,
    ) = ApprovalGroup(
        ownerPartyId = ownerId,
        name = name,
        members = members,
        threshold = threshold,
        lastScaSessionId = UUID.fromString("00000000-0000-0000-0000-000000000755"),
        createdAt = now,
        updatedAt = now,
    )

    @Test
    fun `role preset accepts exact text ceilings and rejects empty capabilities`() {
        val atLimit = preset(name = "n".repeat(100), description = "d".repeat(500))

        assertThat(atLimit.name).isEqualTo("n".repeat(100))
        assertThat(atLimit.description).isEqualTo("d".repeat(500))
        assertThat(atLimit.resourceType).isEqualTo(DelegationResourceType.ACCOUNT)
        assertThat(atLimit.capabilities).containsExactly(DelegationCapability.ACCOUNT_READ_BALANCES)
        assertThat(atLimit.createdAt).isEqualTo(now)
        assertThat(atLimit.updatedAt).isEqualTo(now)
        assertThat(preset(description = "").description).isEmpty()
        assertThatThrownBy { preset(name = "n".repeat(101)) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { preset(description = "d".repeat(501)) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { preset(capabilities = emptySet()) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `portfolio accepts exact name and account-count ceilings`() {
        val fiveHundred = (1..500).map { UUID(0, it.toLong()) }.toSet()
        val atLimit = portfolio(name = "n".repeat(100), accountIds = fiveHundred)

        assertThat(atLimit.name).hasSize(100)
        assertThat(atLimit.accountIds).hasSize(500)
        assertThat(atLimit.ownerPartyId).isEqualTo(ownerId)
        assertThatThrownBy { portfolio(name = "n".repeat(101)) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            portfolio(accountIds = fiveHundred + UUID(1, 501))
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `approval group accepts exact roster ceiling and threshold equal to member count`() {
        val fifty = (1..50).map { UUID(0, it.toLong()) }.toSet()
        val atLimit = group(name = "n".repeat(120), members = fifty, threshold = 50)

        assertThat(atLimit.name).hasSize(120)
        assertThat(atLimit.members).hasSize(50)
        assertThat(atLimit.threshold).isEqualTo(50)
        assertThat(atLimit.revision).isEqualTo(1)
        assertThat(atLimit.active).isTrue()
        assertThatThrownBy { group(name = "n".repeat(121)) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { group(members = fifty + UUID(1, 51), threshold = 1) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { group(members = fifty, threshold = 51) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { group().copy(revision = 0) }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
