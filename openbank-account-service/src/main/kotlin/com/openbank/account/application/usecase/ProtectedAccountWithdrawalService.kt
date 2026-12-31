// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.ProtectedAccountChange
import com.openbank.account.application.port.out.ProtectedAccountRequestRepository
import com.openbank.account.domain.event.ProtectedAccountRequestWithdrawnEvent
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.StaffActor
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.util.UUID

/** Four-eyes withdrawal of a protected-account request: recorded by one identity, decided by another. */
@ApplicationScoped
class ProtectedAccountWithdrawalService(
    private val requests: ProtectedAccountRequestRepository,
    private val clock: Clock,
) {
    /** Record the debtor's signed withdrawal; a second identity must confirm it. */
    suspend fun requestWithdrawal(
        id: UUID,
        by: StaffActor,
        reason: String,
        documentReference: String,
    ): ProtectedAccountRequest {
        val now = clock.instant()
        return requests.transition(id, serializeDebtor = false) { current, _ ->
            ProtectedAccountChange(current.requestWithdrawal(by, reason, documentReference, now), emptyList())
        }
    }

    /** Second identity: confirm (request ends) or decline (pending withdrawal cleared). */
    suspend fun decideWithdrawal(id: UUID, by: StaffActor, confirm: Boolean): ProtectedAccountRequest {
        val now = clock.instant()
        return requests.transition(id, serializeDebtor = false) { current, _ ->
            if (!confirm) return@transition ProtectedAccountChange(current.declineWithdrawal(by), emptyList())
            val withdrawn = current.confirmWithdrawal(by, now)
            val w = checkNotNull(withdrawn.withdrawal)
            ProtectedAccountChange(
                withdrawn,
                listOf(
                    ProtectedAccountRequestWithdrawnEvent(
                        aggregateId = id,
                        version = WITHDRAWN_EVENT_VERSION,
                        partyId = withdrawn.partyId,
                        requestedBy = w.requestedBy,
                        confirmedBy = w.confirmedBy,
                        reason = w.reason,
                        documentReference = w.documentReference,
                        occurredAt = now,
                    ),
                ),
            )
        }
    }

    private companion object {
        const val WITHDRAWN_EVENT_VERSION = 1L
    }
}
