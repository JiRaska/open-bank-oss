// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.workflow

import com.openbank.transaction.infrastructure.client.JournalResponse
import java.util.UUID

/** What the ledger itself holds for a payment whose posting ended without an answer. */
enum class LedgerJournalState {
    /** The payment is booked: the money moved. */
    POSTED,

    /** The ledger holds no journal at this moment. A posting still in flight can land later. */
    ABSENT,

    /** The payment was booked and then reversed in the ledger: the money is back. */
    REVERSED,
}

private const val POSTED_STATUS = "POSTED"
private const val REVERSED_STATUS = "REVERSED"

/**
 * Reads the state from the journals of [transactionId]. The ledger stores a reversal as a second POSTED
 * entry of the same transaction, so a REVERSED original decides before any POSTED entry is looked at.
 * An answer that is neither of these is not a state; it throws, and the question is asked again.
 */
internal fun List<JournalResponse>.stateOf(transactionId: UUID): LedgerJournalState {
    check(all { it.transactionId == transactionId }) { "Ledger answered with journals of another transaction" }
    check(all { it.status == POSTED_STATUS || it.status == REVERSED_STATUS }) {
        "Ledger answered with a journal status this service does not know"
    }
    return when {
        isEmpty() -> LedgerJournalState.ABSENT
        any { it.status == REVERSED_STATUS } -> LedgerJournalState.REVERSED
        else -> LedgerJournalState.POSTED
    }
}
