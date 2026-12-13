// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.account.openapi

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.domain.model.protectedaccount.RedesignationStatus
import com.openbank.account.infrastructure.rest.ProtectedAccountRequestSummary
import com.openbank.account.infrastructure.rest.RedesignationResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.lang.reflect.Modifier

/**
 * Contract test (ADR-0048): the published §304c(4) re-designation and work-list schemas say
 * exactly what the server serialises — field names from the response DTOs, enum values from the
 * domain enums — so a client generated from the spec can neither miss a field nor send a value
 * the service would refuse.
 */
class ProtectedAccountRedesignationOpenApiTest {
    private val spec: JsonNode =
        ObjectMapper().valueToTree(Yaml().load<Any>(File("src/main/resources/openapi.yaml").readText()))
    private val schemas = spec.path("components").path("schemas")

    private fun fields(type: Class<*>): List<String> =
        type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.map { it.name }

    private fun names(node: JsonNode): Set<String> = node.fieldNames().asSequence().toSet()

    private fun enumValues(node: JsonNode): List<String> = node.path("enum").mapNotNull {
        it.takeUnless(JsonNode::isNull)?.asText()
    }

    @Test
    fun `re-designation schema matches the response DTO and the domain enum`() {
        val schema = schemas.path("ProtectedAccountRedesignation")
        assertThat(names(schema.path("properties")))
            .containsExactlyInAnyOrderElementsOf(fields(RedesignationResponse::class.java))
        assertThat(enumValues(schema.path("properties").path("status")))
            .containsExactlyInAnyOrderElementsOf(RedesignationStatus.entries.map { it.name })
    }

    @Test
    fun `work-list item matches the summary DTO and its status filters match the domain`() {
        val schema = schemas.path("ProtectedAccountRequestSummary")
        assertThat(names(schema.path("properties")))
            .containsExactlyInAnyOrderElementsOf(fields(ProtectedAccountRequestSummary::class.java))
        assertThat(enumValues(schema.path("properties").path("status")))
            .containsExactlyInAnyOrderElementsOf(ProtectedAccountRequestStatus.entries.map { it.name })
        val list = spec.path("paths").path("/api/v1/protected-account-requests").path("get")
        val statusParam = list.path("parameters").first { it.path("name").asText() == "status" }
        assertThat(enumValues(statusParam.path("schema")))
            .containsExactlyInAnyOrderElementsOf(ProtectedAccountRequestStatus.entries.map { it.name })
    }

    @Test
    fun `the summary never carries fields the detail does not`() {
        val detail = names(schemas.path("ProtectedAccountRequest").path("properties"))
        val summary = names(schemas.path("ProtectedAccountRequestSummary").path("properties"))
        // redesignationStatus / redesignationDueBy flatten detail.redesignation; overdue is computed.
        assertThat(summary - detail).containsExactlyInAnyOrder("redesignationStatus", "redesignationDueBy", "overdue")
        assertThat(summary).doesNotContain("debtorLegalName", "courtNoticePayerAccount", "proposedBy", "approvedBy")
    }
}
