// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.standingorder.domain.event

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class StandingOrderEventsTest {

    @Test
    fun `created event retains the payment amount and currency`() {
        val event = StandingOrderCreated(
            id = UUID.fromString("00000000-0000-0000-0000-000000000001"),
            partyId = UUID.fromString("00000000-0000-0000-0000-000000000002"),
            currency = "EUR",
            amountMinorUnits = 123_456,
            at = Instant.parse("2026-12-01T03:00:00Z"),
        )

        assertThat(event.amountMinorUnits).isEqualTo(123_456)
        assertThat(event.currency).isEqualTo("EUR")
    }
}
