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
            "/api/v1/factoring/debtor-limit-reviews:",
            "/api/v1/factoring/debtor-limit-reviews/{id}:",
            "/api/v1/factoring/debtor-limit-reviews/{id}/decision:",
            "/api/v1/factoring/companies/{partyId}:",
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
    fun `a proposed buyer limit awaits a separate idempotent decision`() {
        val proposal = endpoint("debtor-limits").substringAfter("    post:")
        val decision = endpoint("debtor-limit-reviews/{id}/decision")
        listOf(proposal, decision).forEach { command ->
            assertTrue(command.contains("#/components/parameters/IdempotencyKey"))
            assertTrue(command.contains("'403':"))
            assertTrue(command.contains("'409':"))
        }
        assertTrue(proposal.contains("'202':"))
        assertTrue(!proposal.contains("'200':"))
        assertTrue(proposal.contains("#/components/schemas/DebtorLimitReview"))
        assertTrue(decision.contains("'200':"))
        assertTrue(decision.contains("#/components/schemas/DebtorLimitDecision"))
        assertTrue(specification.contains("required: [decision, reason]"))
        assertTrue(specification.contains("enum: [APPROVE, REJECT]"))
        val queue = endpoint("debtor-limit-reviews")
        assertTrue(queue.contains("maxItems: 100"))
        assertTrue(queue.contains("#/components/schemas/DebtorLimitReview"))
    }

    @Test
    fun `company links and exact portfolio filters are described separately from search`() {
        val list = endpoint("receivables").substringBefore("    post:")
        assertTrue(list.contains("Select either an exact facilityId or an exact debtorIco"))
        assertTrue(list.contains("name: facilityId, in: query"))
        assertTrue(list.contains("name: debtorIco, in: query"))
    }

    @Test
    fun `company exposure requires current issuer evidence and fails closed on issuer errors`() {
        val company = endpoint("companies/{partyId}")
        assertTrue(company.contains("customer master"))
        assertTrue(company.contains("current KYB attestation"))
        assertTrue(company.contains("merger or revocation"))
        assertTrue(company.contains("attested CZ_ICO"))
        assertTrue(company.contains("separately attested facility ID"))
        assertTrue(company.contains("'200':"))
        assertTrue(company.contains("#/components/schemas/CompanyFactoring"))
        assertTrue(company.contains("both facility and debtor null"))
        assertTrue(company.contains("'403':"))
        assertTrue(company.contains("'503':"))
        assertTrue(specification.contains("required: [partyId, facility, debtor]"))
    }

    @Test
    fun `economic commands require caller idempotency and AI has no approval endpoint`() {
        val requiredIdempotency = "IdempotencyKey: {name: Idempotency-Key, in: header, required: true"
        assertTrue(specification.contains(requiredIdempotency))
        assertTrue(!specification.contains("/ai/approval"))
        assertTrue(specification.contains("Proposal or explicit abstention; never approval"))
    }

    private fun endpoint(path: String) =
        specification.substringAfter("/api/v1/factoring/$path:", "").substringBefore("\n  /api/")
}
