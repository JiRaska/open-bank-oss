// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application.port.out

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import com.openbank.factoring.domain.model.Money
import jakarta.enterprise.context.ApplicationScoped
import java.time.LocalDate

/** AI proposes evidence only; lifecycle, money and limits belong to deterministic commands. */
interface FactoringAiPort {
    fun proposeIntake(documentReference: String, provenance: AiProvenance): AiProposal
}

data class AiProvenance(
    val modelId: String,
    val modelVersion: String,
    val promptHash: String,
    val inputDocumentHash: String,
    val schemaVersion: String,
)

data class IntakeProposal(
    val debtorIco: String,
    val invoiceNumber: String,
    val amount: String,
    val dueDate: String,
    val confidence: Double,
    val rationale: String,
    val evidenceRefs: List<String>,
)

sealed interface AiProposal {
    val provenance: AiProvenance

    data class Proposed(val intake: IntakeProposal, override val provenance: AiProvenance) : AiProposal

    data class Abstained(val reason: String, override val provenance: AiProvenance) : AiProposal
}

object FactoringAiProposalValidator {
    private val mapper = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build()
    private val allowedFields =
        setOf("debtorIco", "invoiceNumber", "amount", "dueDate", "confidence", "rationale", "evidenceRefs")

    fun parse(raw: String, provenance: AiProvenance): AiProposal = try {
        val root = mapper.readTree(raw)
        require(root.isObject && root.fieldNames().asSequence().all { it in allowedFields })
        require(allowedFields.all { root.has(it) })
        require(root["evidenceRefs"].isArray && root["evidenceRefs"].all { it.isTextual && it.asText().isNotBlank() })
        val proposal = IntakeProposal(
            root.text("debtorIco"),
            root.text("invoiceNumber"),
            root.text("amount"),
            root.text("dueDate"),
            root["confidence"].takeIf { it.isNumber }?.doubleValue() ?: Double.NaN,
            root.text("rationale"),
            root["evidenceRefs"].map { it.asText() },
        )
        require(proposal.debtorIco.matches(Regex("[0-9]{8}")) && proposal.invoiceNumber.isNotBlank())
        Money.czk(proposal.amount)
        LocalDate.parse(proposal.dueDate)
        require(
            proposal.confidence in 0.0..1.0 && proposal.rationale.isNotBlank() && proposal.evidenceRefs.isNotEmpty(),
        )
        AiProposal.Proposed(proposal, provenance)
    } catch (_: Exception) {
        AiProposal.Abstained("AI output is missing, malformed or outside the intake proposal schema", provenance)
    }

    private fun JsonNode.text(field: String): String = this[field].takeIf { it?.isTextual == true }?.asText() ?: ""
}

/** Default PoC adapter: deliberately offline and never presents abstention as success. */
@ApplicationScoped
class OfflineFactoringAiAdapter : FactoringAiPort {
    override fun proposeIntake(documentReference: String, provenance: AiProvenance): AiProposal =
        AiProposal.Abstained("No LLM is configured; upload verified evidence and complete manual intake", provenance)
}
