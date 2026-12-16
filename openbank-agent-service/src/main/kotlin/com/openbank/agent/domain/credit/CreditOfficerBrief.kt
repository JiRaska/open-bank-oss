// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.domain.credit

import com.fasterxml.jackson.databind.JsonNode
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

/** Immutable generated evidence plus separate officer feedback about its quality. */
data class CreditOfficerBrief(
    val id: UUID,
    val applicationId: UUID,
    val brief: JsonNode,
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
