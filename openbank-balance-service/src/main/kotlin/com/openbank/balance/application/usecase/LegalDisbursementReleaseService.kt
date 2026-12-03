// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.usecase

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.`in`.ReleaseHoldCommand
import com.openbank.balance.application.port.out.DisbursementStatus
import com.openbank.balance.application.port.out.HoldRepository
import com.openbank.balance.application.port.out.LedgerPermitPort
import com.openbank.balance.application.port.out.LedgerPermitStatus
import com.openbank.balance.application.port.out.LegalFundsRepository
import com.openbank.balance.application.port.out.VoidOutcome
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Releases a PERMITTED legal debit that was never booked, so it stops consuming the debtor's
 * s.304b allowance. Maker-checker: one operator requests, a DIFFERENT operator approves, and the
 * approval goes through only when the ledger itself answers EXPIRED_UNCONSUMED for that permit
 * (CONSUMED means it booked; OPEN means it still could; NONE means the pocket was never fenced,
 * so nothing proves it did not book). Everything else stays held: fail closed.
 */
class LegalDisbursementReleaseService(
    private val repo: LegalFundsRepository,
    private val holds: HoldRepository,
    private val balances: BalanceUseCase,
    private val ledger: LedgerPermitPort,
    private val clock: Clock,
) {
    suspend fun request(transactionId: UUID, operator: String): VoidOutcome =
        repo.requestVoid(transactionId, operator, Instant.now(clock))

    suspend fun approve(transactionId: UUID, operator: String): VoidOutcome {
        val d = repo.find(transactionId) ?: return VoidOutcome.NOT_ELIGIBLE
        if (d.status != DisbursementStatus.PERMITTED) return VoidOutcome.NOT_ELIGIBLE
        if (ledger.permitStatus(d.accountId, d.currency, transactionId) != LedgerPermitStatus.EXPIRED_UNCONSUMED) {
            return VoidOutcome.NOT_ELIGIBLE
        }
        val outcome = repo.approveVoid(transactionId, operator, Instant.now(clock))
        if (outcome == VoidOutcome.VOIDED) {
            // An expired hold still reserves funds until released, so look it up by its key.
            holds.findByNaturalKey(d.accountId, d.currency, transactionId.toString())
                ?.takeIf { it.releasedAt == null }
                ?.let { balances.releaseHold(ReleaseHoldCommand(it.id)) }
        }
        return outcome
    }
}
