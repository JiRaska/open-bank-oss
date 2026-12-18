// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.domain.credit

import java.time.Instant
import java.util.UUID

enum class FeedbackAction { ACCEPT, EDIT, REJECT }

data class CreditOfficerFeedback(
    val id: UUID,
    val briefId: UUID,
    val action: FeedbackAction,
    val editedMemo: String? = null,
    val editDistance: Int? = null,
    val actor: String,
    val createdAt: Instant,
)

data class CreditOfficerFact(val text: String, val pointer: String, val value: String)

data class CreditOfficerSource(val pointer: String, val label: String, val value: String)

data class CreditOfficerOpenItem(val code: String, val message: String, val disposition: String)

data class CreditOfficerPolicy(
    val outcome: String,
    val reasons: List<String>,
    val matchedRuleIds: List<String>,
    val policyVersions: Map<String, Int>,
    val inputSnapshotHash: String?,
)

/** Validated model formatting plus evidence copied deterministically from the dossier. */
data class CreditOfficerBriefContent(
    val summary: String,
    val facts: List<CreditOfficerFact>,
    val openItems: List<CreditOfficerOpenItem>,
    val memo: String,
    val customerExplanation: String,
    val sources: List<CreditOfficerSource>,
    val dossierOpenItems: List<CreditOfficerOpenItem>,
    val policy: CreditOfficerPolicy,
)

/** Immutable generated evidence plus separate officer feedback about its quality. */
data class CreditOfficerBrief(
    val id: UUID,
    val applicationId: UUID,
    val brief: CreditOfficerBriefContent,
    val dossierHash: String,
    val modelId: String,
    val promptVersion: String,
    val actor: String,
    val createdAt: Instant,
    val feedback: FeedbackAction? = null,
    val editedMemo: String? = null,
    val editDistance: Int? = null,
    val feedbackActor: String? = null,
    val feedbackAt: Instant? = null,
    val feedbackHistory: List<CreditOfficerFeedback> = emptyList(),
)
