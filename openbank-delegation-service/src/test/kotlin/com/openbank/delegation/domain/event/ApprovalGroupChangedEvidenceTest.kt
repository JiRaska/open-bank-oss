// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.openbank.delegation.domain.model.ApprovalGroup
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class ApprovalGroupChangedEvidenceTest {
    private val groupId = UUID.fromString("00000000-0000-0000-0000-000000000521")
    private val ownerId = UUID.fromString("00000000-0000-0000-0000-000000000522")
    private val memberId = UUID.fromString("00000000-0000-0000-0000-000000000523")
    private val scaSessionId = UUID.fromString("00000000-0000-0000-0000-000000000524")
    private val occurredAt = Instant.parse("2026-11-29T09:20:00Z")
    private val updatedAt = OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC)

    private fun group(active: Boolean = true) = ApprovalGroup(
        id = groupId,
        ownerPartyId = ownerId,
        name = "Payment approvers",
        members = setOf(memberId),
        threshold = 1,
        revision = 4,
        active = active,
        lastScaSessionId = scaSessionId,
        createdAt = updatedAt.minusDays(1),
        updatedAt = updatedAt,
    )

    @Test
    fun `active group change preserves the complete roster and SCA lineage`() {
        val event = ApprovalGroupChanged.from(group(), "ApprovalGroupActivated", occurredAt)

        assertThat(event.aggregateId).isEqualTo(groupId)
        assertThat(event.ownerPartyId).isEqualTo(ownerId)
        assertThat(event.name).isEqualTo("Payment approvers")
        assertThat(event.members).containsExactly(memberId)
        assertThat(event.threshold).isEqualTo(1)
        assertThat(event.revision).isEqualTo(4)
        assertThat(event.active).isTrue()
        assertThat(event.scaSessionId).isEqualTo(scaSessionId)
        assertThat(event.aggregateType).isEqualTo("ApprovalGroup")
        assertThat(event.eventType).isEqualTo("ApprovalGroupActivated")
        assertThat(event.version).isEqualTo(1)
        assertThat(event.occurredAt).isEqualTo(occurredAt)
    }

    @Test
    fun `inactive group change does not reuse its historical SCA session`() {
        val event = ApprovalGroupChanged.from(group(active = false), "ApprovalGroupDeactivated", occurredAt)

        assertThat(event.active).isFalse()
        assertThat(event.scaSessionId).isNull()
        assertThat(event.eventType).isEqualTo("ApprovalGroupDeactivated")
        assertThat(event.revision).isEqualTo(4)
    }
}
