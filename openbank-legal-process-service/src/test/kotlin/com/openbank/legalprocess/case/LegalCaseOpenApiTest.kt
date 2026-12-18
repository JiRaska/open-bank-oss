// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LegalCaseOpenApiTest {
    private val contract = requireNotNull(javaClass.getResource("/openapi.yaml")).readText()
    private val document = ObjectMapper(YAMLFactory()).readTree(contract)
    private val snapshotSchema = document
        .path("components").path("schemas").path("LegalInstrumentSnapshotRequest")

    @Test
    fun `all case routes operation ids and response statuses are published`() {
        val routes = mapOf(
            "/api/v1/legal-cases:" to listOf("createLegalCase", "listLegalCases"),
            "/api/v1/legal-cases/{caseId}:" to listOf("readLegalCase"),
            "/api/v1/legal-cases/{caseId}/assignment:" to listOf("assignLegalCase"),
            "/api/v1/legal-cases/{caseId}/instruments/{instrumentId}/revisions:" to listOf("reviseLegalCaseInstrument"),
            "/api/v1/legal-cases/{caseId}/timeline:" to listOf("readLegalCaseTimeline"),
        )
        routes.forEach { (route, operations) ->
            assertTrue(contract.contains(route), route)
            operations.forEach { operation -> assertTrue(contract.contains("operationId: $operation"), operation) }
        }
        assertTrue(contract.contains("version: 1.13.0"))
        listOf("\"200\"", "\"201\"", "\"400\"", "\"401\"", "\"403\"", "\"404\"", "\"409\"").forEach {
            assertTrue(contract.contains(it), it)
        }
    }

    @Test
    fun `request and response schemas pin required fields strict DTOs and review-only verification`() {
        listOf(
            "CreateLegalCaseRequest:",
            "LegalInstrumentSnapshotRequest:",
            "LegalCaseAssignmentRequest:",
            "CreateLegalInstrumentRevisionRequest:",
            "LegalCase:",
            "LegalInstrumentRevision:",
            "LegalCaseTimeline:",
            "LegalVerificationReview:",
        ).forEach { assertTrue(contract.contains(it), it) }
        assertTrue(contract.contains("additionalProperties: false"))
        assertTrue(contract.contains("required: [reference, restricted, instrument]"))
        assertTrue(contract.contains("required: [expectedRevision, assignee]"))
        assertTrue(contract.contains("required: [expectedRevision, instrument]"))
        assertEquals(
            listOf(
                "kind",
                "jurisdiction",
                "subjectPartyId",
                "issuedAt",
                "triggerAt",
                "knownAt",
                "authorityReference",
                "packRevision",
                "reviewData",
            ),
            snapshotSchema.required("required").map { it.asText() },
        )
        val evidenceSources = snapshotSchema.required("oneOf")
        assertEquals(
            listOf(listOf("evidenceReceiptId"), listOf("evidenceReference", "evidenceDigest")),
            evidenceSources.map { source -> source.required("required").map { it.asText() } },
        )
        assertTrue(evidenceSources.all { it.has("not") })
        assertEquals("uuid", snapshotSchema.at("/properties/evidenceReceiptId/format").asText())
        assertTrue(contract.contains("enum: [ENFORCEMENT, INFO_REQUEST, INSOLVENCY]"))
        assertTrue(contract.contains("const: REVIEW_REQUIRED"))
        assertFalse(contract.contains("appliedAt"))
    }

    @Test
    fun `stored snapshots always contain resolved evidence`() {
        val storedSnapshot = document
            .path("components").path("schemas").path("LegalInstrumentSnapshot")
        val required = storedSnapshot.path("required").map { it.asText() }
        assertTrue(required.containsAll(listOf("evidenceReference", "evidenceDigest")))
    }

    @Test
    fun `served and published instants remain independently nullable in the complete snapshot`() {
        val snapshot = contract.substringAfter(
            "LegalInstrumentSnapshotRequest:",
        ).substringBefore("LegalCaseAssignmentRequest:")
        assertTrue(snapshot.contains("servedAt: {type: [string, \"null\"], format: date-time}"))
        assertTrue(snapshot.contains("publishedAt: {type: [string, \"null\"], format: date-time}"))
        assertTrue(snapshot.contains("triggerAt: {type: string, format: date-time}"))
        assertTrue(snapshot.contains("knownAt: {type: string, format: date-time}"))
        assertEquals(1, Regex("enum: \\[ENFORCEMENT, INFO_REQUEST, INSOLVENCY\\]").findAll(contract).count())
    }
}
