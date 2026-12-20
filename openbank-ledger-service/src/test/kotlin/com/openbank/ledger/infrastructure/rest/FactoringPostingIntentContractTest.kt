// SPDX-License-Identifier: Apache-2.0
package com.openbank.ledger.infrastructure.rest

import com.openbank.ledger.application.port.out.FactoringPostingIntent
import com.openbank.ledger.domain.event.AccountBookedChangedEvent
import com.openbank.ledger.domain.event.JournalPostedEvent
import com.openbank.libs.authz.Authorize
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml

class FactoringPostingIntentContractTest {
    private val document = requireNotNull(javaClass.getResourceAsStream("/openapi.yaml")).use {
        Yaml().load<Map<*, *>>(it)
    }

    @Test
    fun `the opt-in route publishes the synthetic identity and restricted key contract`() {
        val operation = child(child(child(document, "paths"), "/api/v1/journals/factoring"), "post")
        assertEquals("postFactoringJournal", operation["operationId"])
        val parameters = operation["parameters"] as List<*>
        val header = parameters.filterIsInstance<Map<*, *>>().single { it["name"] == "x-openbank-synthetic" }
        assertEquals("header", header["in"])
        assertEquals(true, header["required"])
        assertEquals(listOf("true"), child(header, "schema")["enum"])
        val requestBody = child(operation, "requestBody")
        assertEquals(true, requestBody["required"])
        val request = child(child(child(requestBody, "content"), "application/json"), "schema")
        val allOf = (request["allOf"] as List<*>).filterIsInstance<Map<*, *>>()
        assertEquals("#/components/schemas/PostJournalRequest", allOf.first()["\$ref"])
        val key = child(child(allOf.last(), "properties"), "idempotencyKey")
        assertEquals(FactoringPostingIntent.MAX_KEY_LENGTH, key["maxLength"])
        val description = child(child(allOf.last(), "properties"), "description")
        assertEquals(FactoringPostingIntent.MAX_DESCRIPTION_LENGTH, description["maxLength"])
        val pattern = Regex(key["pattern"] as String)
        assertTrue(pattern.matches("factoring:funding:example"))
        assertFalse(pattern.matches("factoring:"))
        assertFalse(pattern.matches("transaction:example"))
        val responses = child(operation, "responses")
        assertTrue(setOf("201", "400", "401", "403", "409", "422", "503").all(responses::containsKey))
        val success = child(responses, "201")
        assertTrue(child(success, "headers").containsKey("Idempotent-Replayed"))
        val response = child(child(child(success, "content"), "application/json"), "schema")
        assertEquals("#/components/schemas/JournalEntryResponse", response["\$ref"])
    }

    @Test
    fun `dedicated route uses the existing ledger create permission and marker is not a wire field`() {
        val method = LedgerResource::class.java.declaredMethods.single { it.name == "postFactoringJournal" }
        assertEquals("/factoring", method.getAnnotation(Path::class.java).value)
        assertEquals(listOf("ROLE_API"), method.getAnnotation(RolesAllowed::class.java).value.toList())
        assertEquals("ledger.create", method.getAnnotation(Authorize::class.java).action)
        val schemas = child(child(document, "components"), "schemas")
        listOf("PostJournalRequest", "JournalEntryResponse").forEach {
            assertFalse(child(child(schemas, it), "properties").containsKey("factoringPosting"))
        }
        listOf(
            PostJournalRequest::class.java,
            JournalEntryResponse::class.java,
            JournalPostedEvent::class.java,
            AccountBookedChangedEvent::class.java,
        ).forEach { type ->
            assertFalse(type.declaredFields.any { it.name == "factoringPosting" })
        }
    }

    private fun child(parent: Map<*, *>, name: String): Map<*, *> =
        parent[name] as? Map<*, *> ?: error("Missing OpenAPI node $name")
}
