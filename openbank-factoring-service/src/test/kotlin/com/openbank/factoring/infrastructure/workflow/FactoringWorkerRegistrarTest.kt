// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.workflow

import com.openbank.factoring.infrastructure.client.FactoringAccountingConfiguration
import com.openbank.libs.temporal.TemporalConfig
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.StartupEvent
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class FactoringWorkerRegistrarTest {
    private val deposit = UUID.randomUUID().toString()

    @Test
    fun `a missing or aliased reserve binding must fail before polling accounting work`() {
        for (binding in listOf(FactoringAccountingConfiguration.ZERO_UUID, deposit)) {
            assertThrows(IllegalArgumentException::class.java) {
                register(enabled = true, reserve = binding)
            }
        }
    }

    @Test
    fun `a staged worker can stay off before a chart binding exists`() {
        register(enabled = false, reserve = FactoringAccountingConfiguration.ZERO_UUID)
    }

    private fun register(enabled: Boolean, reserve: String) {
        val accounting = FactoringAccountingConfiguration(
            enabled,
            UUID.randomUUID().toString(),
            UUID.randomUUID().toString(),
            deposit,
            reserve,
            UUID.randomUUID().toString(),
            UUID.randomUUID().toString(),
            UUID.randomUUID().toString(),
        )
        FactoringWorkerRegistrar(
            mockk<TemporalConfig> { every { enabled() } returns true },
            { throw AssertionError("Invalid or inactive chart must not create a Temporal client") },
            { throw AssertionError("No activity may start") },
            accounting,
            workerEnabled = true,
        ).onStart(StartupEvent())
    }
}
