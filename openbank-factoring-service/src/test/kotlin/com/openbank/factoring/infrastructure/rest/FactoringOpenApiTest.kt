// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FactoringOpenApiTest {
    private val specification = requireNotNull(javaClass.getResource("/openapi.yaml")).readText()

    @Test
    fun `all resource endpoints are declared in the API contract`() {
        listOf(
            "/api/v1/factoring/customer/receivables:",
            "/api/v1/factoring/customer/receivables/{id}/estimate:",
            "/api/v1/factoring/overview:",
            "/api/v1/factoring/receivables/{id}/accounting-operations:",
            "/api/v1/factoring/facilities:",
            "/api/v1/factoring/debtor-limits:",
            "/api/v1/factoring/receivables:",
            "/api/v1/factoring/receivables/{id}:",
            "/api/v1/factoring/receivables/{id}/events:",
            "/api/v1/factoring/receivables/{id}/verification:",
            "/api/v1/factoring/receivables/{id}/approval:",
            "/api/v1/factoring/receivables/{id}/funding:",
            "/api/v1/factoring/receivables/{id}/credit-notes:",
            "/api/v1/factoring/receivables/{id}/recourse:",
            "/api/v1/factoring/receipts:",
            "/api/v1/factoring/receipts/{id}:",
            "/api/v1/factoring/receipts/{id}/allocations:",
            "/api/v1/factoring/facilities/{id}/availability:",
            "/api/v1/factoring/accounting-operations/{id}/retry:",
            "/api/v1/factoring/reports/aging:",
            "/api/v1/factoring/facilities/{id}/dilution:",
            "/api/v1/factoring/ai/intake-proposals:",
        ).forEach { path -> assertTrue(specification.contains(path), "Missing OpenAPI path $path") }
    }

    @Test
    fun `economic commands require caller idempotency and AI has no approval endpoint`() {
        val requiredIdempotency = "IdempotencyKey: {name: Idempotency-Key, in: header, required: true"
        assertTrue(specification.contains(requiredIdempotency))
        assertTrue(!specification.contains("/ai/approval"))
        assertTrue(specification.contains("Proposal or explicit abstention; never approval"))
    }
}
