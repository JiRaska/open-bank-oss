// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.application

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.agent.infrastructure.client.ResilienceEvaluationClient
import com.openbank.agent.infrastructure.client.ResilienceEvaluationReader
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class ResilienceEvaluationReaderTest {
    private val client = mockk<ResilienceEvaluationClient>()
    private val reader = ResilienceEvaluationReader(client)
    private val mapper = jacksonObjectMapper()
    private val id = UUID.fromString("fdfe13a6-d4ca-4c48-bb2c-1d70084fb5a4")

    @Test
    fun `returns evaluation only for requested scope`() {
        val response = mapper.readTree(
            """{"id":"$id","scope":{"entityId":"e","establishmentId":"b","arrangementId":"a"},"snapshotId":"s","outcomes":[]}""",
        )
        every { client.evaluation("e", "b", "a", id) } returns response
        assertEquals(response, reader.read("e", "b", "a", id))
        response.withObject("/scope").put("entityId", "other")
        assertThrows(IllegalArgumentException::class.java) { reader.read("e", "b", "a", id) }
    }
}
