// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.swift.infrastructure.outbox

import com.openbank.libs.observability.DomainMetrics
import com.openbank.swift.application.port.out.SwiftOutboxRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class SwiftOutboxDeadLetterGaugeTest {

    @Test
    fun `dead rows stay visible while the backlog is empty`(): Unit = runBlocking {
        val repo = mockk<SwiftOutboxRepository>()
        val metrics = mockk<DomainMetrics>(relaxed = true)
        val supplier = slot<() -> Number>()
        every { metrics.registerOutboxDeadLettered(eq("swift"), capture(supplier)) } returns Unit
        coEvery { repo.countProcessable() } returns 0L
        coEvery { repo.countDead() } returns 2L

        val gauge = SwiftOutboxDeadLetterGauge(repo, metrics)
        gauge.register()
        assertThat(supplier.captured().toLong()).isZero()

        gauge.refresh()
        assertThat(supplier.captured().toLong()).isEqualTo(2L)
    }
}
