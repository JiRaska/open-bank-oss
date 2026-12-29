// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.domain.event

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class PaymentHeldEventEvidenceTest {
    @Test
    fun `hold case event carries complete control step and provenance evidence`() {
        val heldAt = Instant.parse("2026-11-29T08:00:00Z")
        val expiresAt = Instant.parse("2026-11-29T10:00:00Z")
        val debtorPartyId = UUID.fromString("00000000-0000-0000-0000-000000000403")
        val step = PaymentHeldEvent.HeldStep(
            step = "SANCTIONS",
            outcome = "REVIEW",
            decision = "POTENTIAL_MATCH",
            reason = "SANCTIONS_POTENTIAL_MATCH",
            evidence = mapOf("screeningId" to "screen-42", "score" to "91"),
        )
        val event = PaymentHeldEvent(
            paymentId = UUID.fromString("00000000-0000-0000-0000-000000000401"),
            rail = PaymentHeldEvent.RAIL,
            caseKey = "payment-hold:401:2",
            review = 2,
            debtorAccountId = UUID.fromString("00000000-0000-0000-0000-000000000402"),
            debtorPartyId = debtorPartyId,
            customerReference = "DOM-401",
            initiatedBy = "payment-operator",
            initiatorPersonId = "person-401",
            reasons = listOf("SANCTIONS_POTENTIAL_MATCH"),
            steps = listOf(step),
            heldAt = heldAt,
            expiresAt = expiresAt,
            occurredAt = heldAt,
            aggregateRevision = 7,
        )

        assertThat(event.rail).isEqualTo("DOMESTIC")
        assertThat(event.caseKey).isEqualTo("payment-hold:401:2")
        assertThat(event.debtorPartyId).isEqualTo(debtorPartyId)
        assertThat(event.customerReference).isEqualTo("DOM-401")
        assertThat(event.initiatedBy).isEqualTo("payment-operator")
        assertThat(event.initiatorPersonId).isEqualTo("person-401")
        assertThat(event.reasons).containsExactly("SANCTIONS_POTENTIAL_MATCH")
        assertThat(event.steps).containsExactly(step)
        assertThat(event.review).isEqualTo(2)
        assertThat(event.aggregateRevision).isEqualTo(7)
        assertThat(event.eventType).isEqualTo("PAYMENT_HELD")
        assertThat(event.sourceService).isEqualTo("domestic-payment")
        assertThat(step.step).isEqualTo("SANCTIONS")
        assertThat(step.outcome).isEqualTo("REVIEW")
        assertThat(step.decision).isEqualTo("POTENTIAL_MATCH")
        assertThat(step.reason).isEqualTo("SANCTIONS_POTENTIAL_MATCH")
        assertThat(step.evidence).containsExactlyInAnyOrderEntriesOf(
            mapOf("screeningId" to "screen-42", "score" to "91"),
        )
    }
}
