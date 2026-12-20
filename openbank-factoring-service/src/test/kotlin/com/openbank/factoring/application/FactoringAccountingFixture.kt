// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import java.util.UUID

/** Simulates a successful external posting and, if required, its deterministic record-only result. */
internal fun FactoringService.completeFixtureAccounting(operationId: String, hasCustomerSide: Boolean = true) {
    val operation = requireNotNull(accounting(operationId))
    val journalId = UUID.randomUUID().toString()
    journalPosted(operationId, journalId, operation.transactionId)
    completeAccounting(operationId, journalId, operation.transactionId.takeIf { hasCustomerSide })
}
