// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.application

import com.openbank.agent.infrastructure.client.ResilienceEvaluationReader
import com.openbank.agent.infrastructure.rest.ResilienceEvidenceResource
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.NotFoundException
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class ResilienceEvidenceDisabledTest {
    @Test
    fun `disabled evidence never contacts upstream`() {
        val reader = mockk<ResilienceEvaluationReader>()
        val resource = ResilienceEvidenceResource(reader, false)
        assertThrows(NotFoundException::class.java) { resource.evaluation("e", "b", "a", UUID.randomUUID()) }
        verify(exactly = 0) { reader.read(any(), any(), any(), any()) }
    }
}
