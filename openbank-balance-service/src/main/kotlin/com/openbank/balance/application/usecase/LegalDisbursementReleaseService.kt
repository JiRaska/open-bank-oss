// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.usecase

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.`in`.ReleaseHoldCommand
import com.openbank.balance.application.port.out.DisbursementStatus
import com.openbank.balance.application.port.out.HoldRepository
import com.openbank.balance.application.port.out.LedgerPermitPort
import com.openbank.balance.application.port.out.LedgerPermitRevocation
import com.openbank.balance.application.port.out.LegalFundsRepository
import com.openbank.balance.application.port.out.LegalOperator
import com.openbank.balance.application.port.out.LegalReleaseRepository
import com.openbank.balance.application.port.out.VoidOutcome
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Releases a PERMITTED legal debit that was never booked, so it stops consuming the debtor's
 * s.304b allowance. Maker-checker: one operator requests, a DIFFERENT operator approves (compared by
 * username and by token subject; without a subject nobody requests or approves), and the approval
 * goes through only when the hold was not released by a booking AND the ledger, under the
 * account's restriction lock, finds no posting of the transaction in the JOURNAL and revokes the
 * expired permit (REVOKED), or never issued one (NONE). BOOKED or OPEN leave it held: fail closed.
 */
class LegalDisbursementReleaseService(
    private val repo: LegalFundsRepository,
    private val release: LegalReleaseRepository,
    private val holds: HoldRepository,
    private val balances: BalanceUseCase,
    private val ledger: LedgerPermitPort,
    private val clock: Clock,
) {
    suspend fun request(transactionId: UUID, operator: LegalOperator): VoidOutcome = if (operator.subject == null) {
        VoidOutcome.SAME_OPERATOR
    } else {
        release.requestVoid(transactionId, operator, Instant.now(clock))
    }

    suspend fun approve(transactionId: UUID, operator: LegalOperator): VoidOutcome {
        if (operator.subject == null) return VoidOutcome.SAME_OPERATOR
        val d = repo.find(transactionId) ?: return VoidOutcome.NOT_ELIGIBLE
        if (d.status != DisbursementStatus.PERMITTED) return VoidOutcome.NOT_ELIGIBLE
        val request = release.voidRequest(transactionId) ?: return VoidOutcome.NOT_ELIGIBLE
        if (request.requestedBy(operator)) return VoidOutcome.SAME_OPERATOR
        // Requested before the subject was recorded: the request has to be made again.
        if (request.maker.subject == null) return VoidOutcome.NOT_ELIGIBLE
        // The ledger projection releases the hold when the posting books: a released hold is a
        // booking (or an earlier release), never something to release again.
        val hold = holds.findByNaturalKey(d.accountId, d.currency, transactionId.toString())
        if (hold == null || hold.releasedAt != null) return VoidOutcome.NOT_ELIGIBLE
        // Atomically at the ledger: BOOKED (journal) wins; otherwise the expired permit is revoked
        // and can never be claimed afterwards, so the release cannot race an in-flight posting.
        val revocation = ledger.revoke(d.accountId, d.currency, transactionId)
        if (revocation != LedgerPermitRevocation.REVOKED && revocation != LedgerPermitRevocation.NONE) {
            return VoidOutcome.NOT_ELIGIBLE
        }
        val outcome = release.approveVoid(transactionId, operator, Instant.now(clock))
        if (outcome == VoidOutcome.VOIDED) {
            balances.releaseHold(ReleaseHoldCommand(hold.id, legalWorkflow = true))
        }
        return outcome
    }
}
