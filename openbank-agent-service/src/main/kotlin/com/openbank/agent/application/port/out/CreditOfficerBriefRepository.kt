// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.application.port.out

import com.openbank.agent.domain.credit.CreditOfficerBrief
import com.openbank.agent.domain.credit.FeedbackAction
import java.time.Instant
import java.util.UUID

interface CreditOfficerBriefRepository {
    fun insert(record: CreditOfficerBrief)
    fun findById(id: UUID): CreditOfficerBrief?
    fun findLatestByApplicationId(applicationId: UUID): CreditOfficerBrief?
    fun recordFeedback(
        id: UUID,
        action: FeedbackAction,
        editedMemo: String?,
        editDistance: Int?,
        actor: String,
        at: Instant,
    ): Boolean
}
