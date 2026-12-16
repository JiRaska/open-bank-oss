// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
package com.openbank.lending.domain.model

import java.util.UUID

/** Versioned read-only evidence for an officer copilot. No framework or model-generated decisions. */
data class OfficerDossier(
    val schemaVersion: Int,
    val applicationId: UUID,
    val facts: List<SourceFact>,
    val openItems: List<DossierOpenItem>,
    val policy: PolicyOutcome,
) {
    fun fact(pointer: String): SourceFact? = facts.firstOrNull { it.pointer == pointer }

    companion object {
        fun from(application: LoanApplication): OfficerDossier = OfficerDossier(
            schemaVersion = 1,
            applicationId = application.id.value,
            facts = facts(application),
            openItems = openItems(application),
            policy = policy(application),
        )

        private fun facts(application: LoanApplication): List<SourceFact> = buildList {
            fact("/application/id", "Application id", application.id.value.toString())
            fact("/application/partyId", "Party id", application.partyId.toString())
            fact("/application/status", "Lifecycle state", application.status.name)
            fact("/application/createdAt", "Created at", application.createdAt.toString())
            fact("/financial/requestedAmount", "Requested amount", application.requestedAmount.amount.toPlainString())
            fact("/financial/currency", "Currency", application.requestedAmount.currency.code)
            fact("/financial/termPeriods", "Term in periods", application.termPeriods.toString())
            fact("/financial/periodsPerYear", "Periods per year", application.periodsPerYear.toString())
            fact("/financial/nominalAnnualRate", "Nominal annual rate", application.nominalAnnualRate.toPlainString())
            optionalFacts(application)
            fact("/policy/outcome", "Engine outcome", application.decisionOutcome ?: UNKNOWN)
        }

        private fun MutableList<SourceFact>.optionalFacts(application: LoanApplication) {
            application.jurisdiction?.let { fact("/application/jurisdiction", "Jurisdiction", it) }
            application.productType?.let { fact("/application/productType", "Product type", it) }
            application.packVersion?.let { fact("/application/packVersion", "Pack version", it.toString()) }
            application.verifiedIncomeMonthly?.let {
                fact("/financial/verifiedIncomeMonthly", "Verified monthly income", it.amount.toPlainString())
            }
            application.existingDebtServiceMonthly?.let {
                fact(
                    "/financial/existingDebtServiceMonthly",
                    "Existing monthly debt service",
                    it.amount.toPlainString(),
                )
            }
            application.existingDebtOutstanding?.let {
                fact("/financial/existingDebtOutstanding", "Existing debt outstanding", it.amount.toPlainString())
            }
            application.ageYears?.let { fact("/applicant/ageYears", "Age in years", it.toString()) }
            application.residency?.let { fact("/applicant/residency", "Residency", it) }
            application.employmentTenureMonths?.let {
                fact("/applicant/employmentTenureMonths", "Employment tenure in months", it.toString())
            }
            application.decisionDsti?.let { fact("/financial/dsti", "Decision DSTI", it.toPlainString()) }
            application.decisionDti?.let { fact("/financial/dti", "Decision DTI", it.toPlainString()) }
        }

        private fun openItems(application: LoanApplication): List<DossierOpenItem> = buildList {
            if (application.verifiedIncomeMonthly == null) {
                add(DossierOpenItem("VERIFIED_INCOME_MISSING", "Verified monthly income is missing.", REFER))
            }
            if (application.decisionOutcome == null) {
                add(
                    DossierOpenItem(
                        "ENGINE_OUTCOME_MISSING",
                        "The decision engine has not recorded an outcome.",
                        REFER,
                    ),
                )
            }
        }

        private fun policy(application: LoanApplication): PolicyOutcome = PolicyOutcome(
            outcome = application.decisionOutcome ?: UNKNOWN,
            reasons = DecisionEvidenceCodec.reasons(application.decisionReasons).map { it.code },
            matchedRuleIds = DecisionEvidenceCodec.matchedRuleIds(application.decisionMatchedRules),
            policyVersions = DecisionEvidenceCodec.policyVersions(application.policyVersions),
            inputSnapshotHash = application.decisionInputHash,
        )

        private fun MutableList<SourceFact>.fact(pointer: String, label: String, value: String) {
            add(SourceFact(pointer, label, value))
        }

        private const val UNKNOWN = "UNKNOWN"
        private const val REFER = "REFER"
    }
}

data class SourceFact(val pointer: String, val label: String, val value: String)

data class DossierOpenItem(val code: String, val message: String, val disposition: String)

data class PolicyOutcome(
    val outcome: String,
    val reasons: List<String>,
    val matchedRuleIds: List<String>,
    val policyVersions: Map<String, Int>,
    val inputSnapshotHash: String?,
)
