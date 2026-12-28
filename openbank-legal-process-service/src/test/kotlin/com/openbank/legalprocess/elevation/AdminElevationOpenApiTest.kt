// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** ADR-0406: every elevation route is published, and the request schema pins what the service validates. */
class AdminElevationOpenApiTest {
    private val spec = ObjectMapper(YAMLFactory()).readTree(requireNotNull(javaClass.getResource("/openapi.yaml")))

    @Test
    fun `elevation routes and their operation ids are published`() {
        mapOf(
            "/api/v1/admin-elevations" to ("post" to "requestAdminElevation"),
            "/api/v1/admin-elevations/config" to ("get" to "readAdminElevationConfig"),
            "/api/v1/admin-elevations/current" to ("get" to "readCurrentAdminElevation"),
            "/api/v1/admin-elevations/current/end" to ("post" to "endAdminElevation"),
            "/api/v1/admin-elevations/{elevationId}/approve" to ("post" to "approveAdminElevation"),
            "/api/v1/admin-elevations/{elevationId}/reject" to ("post" to "rejectAdminElevation"),
            "/api/v1/admin-elevations/pending" to ("get" to "listPendingAdminElevations"),
            "/api/v1/internal/admin-elevations/live" to ("get" to "verifyLiveAdminElevation"),
            "/api/v1/internal/admin-elevations/{elevationId}/uses" to ("post" to "recordAdminElevationUse"),
        ).forEach { (path, op) ->
            assertEquals(op.second, spec.path("paths").path(path).path(op.first).path("operationId").asText(), path)
        }
    }

    @Test
    fun `no elevation description is cut off into stray null keys`() {
        fun strayKeys(node: JsonNode): List<String> =
            node.properties().flatMap { (key, value) -> if (value.isNull) listOf(key) else strayKeys(value) } +
                node.filter { node.isArray }.flatMap(::strayKeys)
        val paths = spec.path("paths").properties().filter { "admin-elevations" in it.key }.map { it.value }
        val schemas = spec.path("components").path("schemas").properties()
            .filter { "AdminElevation" in it.key }.map { it.value }
        assertTrue(paths.size > 1 && schemas.size > 1)
        assertEquals(emptyList<String>(), (paths + schemas).flatMap(::strayKeys))
    }

    @Test
    fun `the scope names one UUID everywhere and restricted must be acknowledged`() {
        val request = spec.path("components").path("schemas").path("AdminElevationRequest")
        assertEquals("uuid", request.path("properties").path("caseId").path("format").asText())
        assertTrue(request.path("description").asText().contains("restricted=true"))
        assertTrue(request.path("description").asText().contains("caseId"))
        for (name in listOf("AdminElevation", "PendingAdminElevation", "AdminElevationApproval")) {
            val required = spec.path("components").path("schemas").path(name).path("required").map { it.asText() }
            assertTrue("restricted" in required, name)
            val properties = spec.path("components").path("schemas").path(name).path("properties")
            assertEquals("uuid", properties.path("caseId").path("format").asText(), name)
        }
    }

    @Test
    fun `the request schema matches the service's validation`() {
        val schema = spec.path("components").path("schemas").path("AdminElevationRequest")
        assertEquals(
            setOf("reason", "ticketRef", "roles", "access"),
            schema.path("required").map {
                it.asText()
            }.toSet(),
        )
        assertEquals(MIN_REASON_LENGTH, schema.path("properties").path("reason").path("minLength").asInt())
        assertEquals(TICKET_REF.pattern, schema.path("properties").path("ticketRef").path("pattern").asText())
        assertEquals(
            ELEVATABLE_ROLES,
            schema.path("properties").path("roles").path("items").path("enum").map {
                it.asText()
            }.toSet(),
        )
        assertTrue(
            schema.path("properties").path("roles").path("items").path("enum").none {
                it.asText() ==
                    "legal:restricted"
            },
        )
    }
}
