// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.statement.application.port.out.PocketPosting
import com.openbank.statement.application.usecase.UnbackedCheckResult
import com.openbank.statement.application.usecase.UnbackedPosting
import com.openbank.statement.application.usecase.UnbackedPostingCheck
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The gauge is a standing state: it reports the last sweep, and returns to 0 once orphans are gone. */
class UnbackedPostingCheckSchedulerTest {

    private val registry = SimpleMeterRegistry()
    private val sut = UnbackedPostingCheckScheduler(mockk<UnbackedPostingCheck>(), registry, DomainMetrics(), true, 35)

    private fun orphan(ccy: String) = UnbackedPosting(
        UUID.randomUUID(),
        ccy,
        PocketPosting("j", "t", LocalDate.parse("2026-11-15"), BigDecimal("-99.00")),
    )

    private fun gauge(ccy: String) =
        registry.find("openbank_statement_unbacked_postings").tag("currency", ccy).gauge()?.value()

    @Test
    fun `publishes the count per currency, and resets a currency whose orphans are resolved`() {
        sut.publish(UnbackedCheckResult(3, 0, listOf(orphan("CZK"), orphan("CZK")), setOf("CZK", "EUR")))
        assertThat(gauge("CZK")).isEqualTo(2.0)
        assertThat(gauge("EUR")).isEqualTo(0.0)

        // Next sweep: CZK pocket no longer read at all (e.g. account closed) - must not hold 2.
        sut.publish(UnbackedCheckResult(1, 0, emptyList(), setOf("EUR")))
        assertThat(gauge("CZK")).isEqualTo(0.0)
    }

    @Test
    fun `liveness success only when at least one pocket was read and none failed`() {
        assertThat(sut.isCompleteRun(UnbackedCheckResult(3, 0, emptyList(), setOf("CZK")))).isTrue()
        assertThat(sut.isCompleteRun(UnbackedCheckResult(0, 5, emptyList(), emptySet()))).isFalse() // all unreadable
        assertThat(sut.isCompleteRun(UnbackedCheckResult(0, 0, emptyList(), emptySet()))).isFalse() // read nothing
        assertThat(sut.isCompleteRun(UnbackedCheckResult(3, 1, emptyList(), setOf("CZK")))).isFalse() // partial
    }

    @Test
    fun `a non-ISO currency is published under the bounded invalid label`() {
        sut.publish(UnbackedCheckResult(1, 0, listOf(orphan("czk"), orphan("CZK1")), setOf("czk", "CZK1")))
        assertThat(gauge("invalid")).isEqualTo(2.0)
        assertThat(registry.find("openbank_statement_unbacked_postings").tag("currency", "czk").gauge()).isNull()
        assertThat(registry.find("openbank_statement_unbacked_postings").tag("currency", "CZK1").gauge()).isNull()
    }

    @Test
    fun `the pocket-error gauge is absent until a sweep completes, then reports the last sweep`() {
        val errors = { registry.find("openbank_statement_unbacked_check_pocket_errors").gauge()?.value() }
        assertThat(errors()).isNull() // a restarted pod must not report a 0 it has not measured
        sut.publish(UnbackedCheckResult(3, 2, emptyList(), setOf("CZK")))
        assertThat(errors()).isEqualTo(2.0)
        sut.publish(UnbackedCheckResult(5, 0, emptyList(), setOf("CZK")))
        assertThat(errors()).isEqualTo(0.0)
    }
}
