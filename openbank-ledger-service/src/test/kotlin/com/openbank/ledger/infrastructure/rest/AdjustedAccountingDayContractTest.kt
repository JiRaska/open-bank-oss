// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.infrastructure.rest

import com.openbank.ledger.application.port.`in`.AccountingDayUseCase
import com.openbank.ledger.application.port.`in`.TransitionAccountingDayCommand
import com.openbank.ledger.domain.model.AccountingDayRecord
import com.openbank.ledger.domain.model.AccountingDayStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.security.Principal
import java.time.Instant
import java.time.LocalDate

class AdjustedAccountingDayContractTest {
    @Test
    fun `only the dedicated action requests an adjusted close and takes its actor from identity`(): Unit = runBlocking {
        val date = LocalDate.of(2026, 3, 3)
        val at = Instant.parse("2026-03-04T06:00:00Z")
        val cutoff = AccountingDayRecord.open(date, at, "maker").transitionTo(AccountingDayStatus.CUTOFF, "maker", at)
        val useCase = mockk<AccountingDayUseCase>()
        val command = TransitionAccountingDayCommand(date, AccountingDayStatus.ADJUSTED, "checker")
        coEvery { useCase.transition(command) } returns cutoff.transitionTo(AccountingDayStatus.ADJUSTED, "checker", at)
        val resource = AccountingDayResource(useCase)
        resource.identity = mockk<SecurityIdentity> {
            every { principal } returns Principal { "checker" }
        }

        assertThatThrownBy { runBlocking { resource.transition(date.toString(), "ADJUSTED") } }
            .isInstanceOf(WebApplicationException::class.java)
        assertThatThrownBy { runBlocking { resource.adjustedClose(date.toString(), null) } }
            .isInstanceOf(WebApplicationException::class.java)
        val wrongDayKey = "adjusted-close:${date.plusDays(1)}"
        assertThatThrownBy { runBlocking { resource.adjustedClose(date.toString(), wrongDayKey) } }
            .isInstanceOf(WebApplicationException::class.java)
        val response = resource.adjustedClose(date.toString(), "adjusted-close:$date")
        assertThat(response.status).isEqualTo(200)
        assertThat((response.entity as AccountingDayResponse).adjusted).isTrue()
    }

    @Test
    fun `v1 preserves historical status and distinguishes the terminal decision`() {
        val at = Instant.parse("2026-03-04T06:00:00Z")
        val cutoff = AccountingDayRecord.open(LocalDate.of(2026, 3, 3), at, "operator")
            .transitionTo(AccountingDayStatus.CUTOFF, "operator", at)
        val adjusted = cutoff.transitionTo(AccountingDayStatus.ADJUSTED, "checker", at).toResponse()

        assertThat(cutoff.toResponse().adjusted).isFalse()
        assertThat(adjusted.status).isEqualTo(HistoricalDayStatus.CUTOFF)
        assertThat(adjusted.adjusted).isTrue()
        assertThat(adjusted.acceptsPostings).isFalse()
        assertThat(adjusted.tiedOutAt).isNull()
    }
}
