// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.account.openapi

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.domain.model.protectedaccount.RedesignationStatus
import com.openbank.account.infrastructure.rest.ProtectedAccountRequestResponse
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
    fun `request detail matches the response DTO, and a missing filer is a documented null`() {
        val schema = schemas.path("ProtectedAccountRequest")
        assertThat(names(schema.path("properties")))
            .containsExactlyInAnyOrderElementsOf(fields(ProtectedAccountRequestResponse::class.java))
        val filer = schema.path("properties").path("requestedBy")
        assertThat(filer.path("type").map { it.asText() }).containsExactlyInAnyOrder("string", "null")
        assertThat(schema.path("required").map { it.asText() }).doesNotContain("requestedBy")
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
    fun `review versions are required for decisions and remain private to detail`() {
        val detail = schemas.path("ProtectedAccountRedesignation")
        val reviewVersion = detail.path("properties").path("reviewVersion")
        assertThat(detail.path("required").map { it.asText() }).contains("reviewVersion")
        assertThat(reviewVersion.path("type").asText()).isEqualTo("integer")
        assertThat(reviewVersion.path("format").asText()).isEqualTo("int64")

        val paths = spec.path("paths")
        val confirm = paths.path("/api/v1/protected-account-requests/{id}/redesignation/confirm").path("post")
        val reject = paths.path("/api/v1/protected-account-requests/{id}/redesignation/reject").path("post")
        val confirmSchema = schemas.path("ProtectedAccountRedesignationConfirmation")
        val rejectSchema = schemas.path("ProtectedAccountRedesignationRejection")
        assertThat(confirm.path("requestBody").path("required").asBoolean()).isTrue()
        val confirmBody = confirm.path("requestBody").path("content").path("application/json").path("schema")
        assertThat(confirmBody.path("\$ref").asText())
            .isEqualTo("#/components/schemas/ProtectedAccountRedesignationConfirmation")
        assertThat(confirmSchema.path("required").map { it.asText() }).containsExactly("expectedVersion")
        assertThat(reject.path("requestBody").path("required").asBoolean()).isTrue()
        val rejectBody = reject.path("requestBody").path("content").path("application/json").path("schema")
        assertThat(rejectBody.path("\$ref").asText())
            .isEqualTo("#/components/schemas/ProtectedAccountRedesignationRejection")
        assertThat(rejectSchema.path("required").map { it.asText() })
            .containsExactlyInAnyOrder("expectedVersion", "reason")
        for (schema in listOf(confirmSchema, rejectSchema)) {
            val expected = schema.path("properties").path("expectedVersion")
            assertThat(expected.path("type").asText()).isEqualTo("integer")
            assertThat(expected.path("format").asText()).isEqualTo("int64")
            assertThat(expected.path("minimum").asLong()).isZero()
        }
        assertThat(confirm.path("responses").path("409").path("description").asText())
            .contains("expectedVersion", "stale")
        assertThat(reject.path("responses").path("409").path("description").asText())
            .contains("expectedVersion", "stale")
        assertThat(names(schemas.path("ProtectedAccountRequestSummary").path("properties")))
            .doesNotContain("reviewVersion")
    }

    @Test
    fun `the summary never carries fields the detail does not`() {
        val detail = names(schemas.path("ProtectedAccountRequest").path("properties"))
        val summary = names(schemas.path("ProtectedAccountRequestSummary").path("properties"))
        // redesignationStatus / redesignationDueBy flatten detail.redesignation; overdue is computed.
        assertThat(summary - detail).containsExactlyInAnyOrder("redesignationStatus", "redesignationDueBy", "overdue")
        assertThat(summary)
            .doesNotContain("debtorLegalName", "courtNoticePayerAccount", "requestedBy", "proposedBy", "approvedBy")
    }
}
