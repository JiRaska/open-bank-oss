// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.openbank.delegation.domain.model.DelegationRecertificationAudience
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class DelegationRecertificationEventEvidenceTest {
    private val grantId = UUID.fromString("00000000-0000-0000-0000-000000000511")
    private val recertificationId = UUID.fromString("00000000-0000-0000-0000-000000000512")
    private val grantorId = UUID.fromString("00000000-0000-0000-0000-000000000513")
    private val occurredAt = Instant.parse("2026-11-29T09:10:00Z")

    @Test
    fun `due event preserves review audience and optimistic lifecycle evidence`() {
        val event = DelegationRecertificationDue(
            aggregateId = grantId,
            recertificationId = recertificationId,
            grantorPartyId = grantorId,
            expectedLifecycleRevision = 12,
            audience = DelegationRecertificationAudience.CORPORATE,
            occurredAt = occurredAt,
        )

        assertThat(event.aggregateId).isEqualTo(grantId)
        assertThat(event.recertificationId).isEqualTo(recertificationId)
        assertThat(event.grantorPartyId).isEqualTo(grantorId)
        assertThat(event.expectedLifecycleRevision).isEqualTo(12)
        assertThat(event.audience).isEqualTo(DelegationRecertificationAudience.CORPORATE)
        assertThat(event.aggregateType).isEqualTo("DelegationRecertificationCycle")
        assertThat(event.eventType).isEqualTo("DelegationRecertificationDue")
        assertThat(event.version).isEqualTo(1)
        assertThat(event.occurredAt).isEqualTo(occurredAt)
    }

    @Test
    fun `confirmed event preserves the exact reviewed grant revision`() {
        val event = DelegationRecertificationConfirmed(
            aggregateId = grantId,
            recertificationId = recertificationId,
            grantorPartyId = grantorId,
            expectedLifecycleRevision = 13,
            occurredAt = occurredAt,
        )

        assertThat(event.aggregateId).isEqualTo(grantId)
        assertThat(event.recertificationId).isEqualTo(recertificationId)
        assertThat(event.grantorPartyId).isEqualTo(grantorId)
        assertThat(event.expectedLifecycleRevision).isEqualTo(13)
        assertThat(event.aggregateType).isEqualTo("DelegationRecertificationCycle")
        assertThat(event.eventType).isEqualTo("DelegationRecertificationConfirmed")
        assertThat(event.version).isEqualTo(1)
        assertThat(event.occurredAt).isEqualTo(occurredAt)
    }
}
