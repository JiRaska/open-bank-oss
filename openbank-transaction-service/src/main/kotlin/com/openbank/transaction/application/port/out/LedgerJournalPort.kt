// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.port.out

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Read-only view of one ledger journal entry (ADR-0392 item 3). Deliberately a READ port with no
 * posting method: the record-only use case depends on this and nothing that can post.
 */
interface LedgerJournalPort {
    /**
     * The journal entry, or null when the ledger answers 404.
     * @throws LedgerJournalUnavailableException on 5xx, timeout or transport failure.
     */
    suspend fun findJournal(journalId: UUID): LedgerJournalView?
}

data class LedgerJournalView(
    val id: UUID,
    val transactionId: UUID,
    val status: String,
    val entryDate: LocalDate,
    val valueDate: LocalDate,
    val lines: List<LedgerJournalLineView>,
    /** The authenticated principal the ledger stamped at posting time; null when the poster sent no origin. */
    val originSubmitter: String? = null,
    val synthetic: Boolean = false,
)

data class LedgerJournalLineView(
    val subAccountId: UUID?,
    val side: String,
    val amount: BigDecimal,
    val currencyCode: String,
)

class LedgerJournalUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
