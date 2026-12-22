// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.application.port.out.AiProposal
import com.openbank.factoring.application.port.out.AiProvenance
import com.openbank.factoring.application.port.out.FactoringAiProposalValidator
import com.openbank.factoring.application.port.out.OfflineFactoringAiAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FactoringAiProposalTest {
    private val provenance = AiProvenance("model", "v1", "prompt-hash", "document-hash", "factoring-intake-v1")

    @Test
    fun `a valid proposal is evidence only and carries no authority to change money or state`() {
        val raw = """
            {"debtorIco":"12345678","invoiceNumber":"INV-1","amount":"100.00",
            "dueDate":"2027-01-31","confidence":0.9,"rationale":"All fields agree",
            "evidenceRefs":["page-1"]}
        """.trimIndent()
        val result = FactoringAiProposalValidator.parse(raw, provenance)
        val proposal = (result as AiProposal.Proposed).intake
        assertEquals("12345678", proposal.debtorIco)
        assertTrue(
            AiProposal.Proposed::class.java.declaredFields.none {
                it.name in
                    setOf("status", "approved", "fundedAmount", "limit")
            },
        )
    }

    @Test
    fun `unknown or missing fields and malformed evidence abstain without a side effect`() {
        val unknown = """
            {"debtorIco":"12345678","invoiceNumber":"INV-1","amount":"100.00",
            "dueDate":"2027-01-31","confidence":0.9,"rationale":"x",
            "evidenceRefs":[],"approve":true}
        """.trimIndent()
        val malformed = """{"debtorIco":"12345678","amount":"free","confidence":3}"""
        assertTrue(FactoringAiProposalValidator.parse(unknown, provenance) is AiProposal.Abstained)
        val duplicate = """
            {"debtorIco":"12345678","debtorIco":"87654321","invoiceNumber":"INV-1",
            "amount":"100.00","dueDate":"2027-01-31","confidence":0.9,
            "rationale":"x","evidenceRefs":["page-1"]}
        """.trimIndent()
        assertTrue(FactoringAiProposalValidator.parse(malformed, provenance) is AiProposal.Abstained)
        assertTrue(FactoringAiProposalValidator.parse(duplicate, provenance) is AiProposal.Abstained)
        assertTrue(OfflineFactoringAiAdapter().proposeIntake("document", provenance) is AiProposal.Abstained)
    }
}
