// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.workflow

import com.openbank.transaction.application.usecase.isDisputeRefund
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.infrastructure.client.BookedJournalRequest
import com.openbank.transaction.infrastructure.client.LedgerCallGuard
import com.openbank.transaction.infrastructure.client.PostJournalRequest
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.temporal.failure.ApplicationFailure
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import java.util.UUID

private const val POSTED = "POSTED"
private const val UNPROCESSABLE = 422

/** Answers that stay the same however often the same posting is sent. 409 covers a closed day or period. */
private val PERMANENT_REFUSALS = setOf(
    Response.Status.BAD_REQUEST.statusCode,
    Response.Status.NOT_FOUND.statusCode,
    Response.Status.CONFLICT.statusCode,
    UNPROCESSABLE,
)

/** Posts [journal]. A refund needs the ledger's own answer, see [LedgerCallGuard.postRefundJournal]. */
internal suspend fun LedgerCallGuard.post(transaction: Transaction, journal: PostJournalRequest): UUID {
    val posted = if (transaction.isDisputeRefund()) {
        postRefundJournal(journal, transaction.synthetic)
    } else {
        postJournal(journal, synthetic = transaction.synthetic)
    }
    return posted.awaitSuspending().id
}

internal suspend fun LedgerCallGuard.post(transaction: Transaction, journal: BookedJournalRequest): UUID {
    val posted = if (transaction.isDisputeRefund()) postBookedRefundJournal(journal) else postBookedJournal(journal)
    return posted.awaitSuspending().id
}

/**
 * Runs [post] and lets a refund end when the ledger refuses it for good. The branch workflow retries
 * without a limit, so without this the customer would wait for a refund nobody was told to pay.
 *
 * A refusal alone does not prove that nothing was posted: an earlier answer may have been lost, and a
 * repeat with other attribution is a 409. So the ledger is asked before the refund goes to a person.
 * If it cannot be asked, the activity fails and is retried. Every other payment behaves as before.
 */
internal suspend fun LedgerCallGuard.postingOrRefusal(transaction: Transaction, post: suspend () -> UUID): UUID = try {
    post()
} catch (refused: WebApplicationException) {
    val status = refused.response?.status
    if (!transaction.isDisputeRefund() || status !in PERMANENT_REFUSALS) throw refused
    journalsOf(transaction.id).awaitSuspending().firstOrNull { it.status == POSTED }?.id
        ?: throw ApplicationFailure.newNonRetryableFailureWithCause(
            "Ledger refused the refund with status $status",
            "RefundRefusedByLedger",
            refused,
        )
}
