// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.domain.model.DebtorLimitDecision
import com.openbank.factoring.domain.model.Money
import com.openbank.libs.governance.StaffIdentity
import java.util.UUID

/** Simulates a successful external posting and, if required, its deterministic record-only result. */
internal fun FactoringService.completeFixtureAccounting(operationId: String, hasCustomerSide: Boolean = true) {
    val operation = requireNotNull(accounting(operationId))
    val journalId = UUID.randomUUID().toString()
    journalPosted(operationId, journalId, operation.transactionId)
    completeAccounting(operationId, journalId, operation.transactionId.takeIf { hasCustomerSide })
}

/** The database-backed fixtures use the same person-bound review as the operator API. */
internal fun DebtorLimitReviewService.approveFixtureLimit(ico: String, limit: Money, key: String, maker: String) {
    val proposal = propose(ico, limit, key, StaffIdentity(maker, "staff-$maker", true))
    val checker = StaffIdentity("checker", "staff-2", true)
    decide(proposal.id, DebtorLimitDecision.APPROVE, "Fixture", "approve-$key", checker)
}
