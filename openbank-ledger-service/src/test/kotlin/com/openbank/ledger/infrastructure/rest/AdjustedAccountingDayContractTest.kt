// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.infrastructure.rest

import com.openbank.ledger.domain.model.AccountingDayRecord
import com.openbank.ledger.domain.model.AccountingDayStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate

class AdjustedAccountingDayContractTest {
    @Test
    fun `v1 preserves historical status and distinguishes the terminal decision`() {
        val at = Instant.parse("2026-03-04T06:00:00Z")
        val cutoff = AccountingDayRecord.open(LocalDate.of(2026, 3, 3), at, "operator")
            .transitionTo(AccountingDayStatus.CUTOFF, "operator", at)
        val adjusted = cutoff.transitionTo(AccountingDayStatus.ADJUSTED, "checker", at).toResponse()

        assertThat(cutoff.toResponse().adjusted).isFalse()
        assertThat(adjusted.status).isEqualTo("CUTOFF")
        assertThat(adjusted.adjusted).isTrue()
        assertThat(adjusted.acceptsPostings).isFalse()
        assertThat(adjusted.tiedOutAt).isNull()
    }
}
