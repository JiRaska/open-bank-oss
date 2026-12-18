// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.port.out

import com.openbank.transaction.application.port.`in`.PocketSide
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.TransactionType
import java.util.UUID

/**
 * ADR-0392 journal-origin enforcement. While false, a journal the ledger stored WITHOUT an origin
 * is accepted and counted as `journal_origin_missing` (the producers do not send one yet); once all
 * producers send it, `openbank.transaction.record-only.require-journal-origin=true` makes a missing
 * origin a 422 `journal_not_owned`. A PRESENT origin from the wrong submitter is refused either way.
 */
fun interface RecordOnlyPolicy {
    fun requireJournalOrigin(): Boolean

    /**
     * Whether what [producer] may record is configured. False is our fault, not the producer's: it is told
     * to retry (503), because a final refusal would mark a journal that is already posted as failed.
     */
    fun isConfigured(producer: RecordOnlyProducer): Boolean = !producer.syntheticOnly

    /**
     * Whether [producer] may record [type] against the [side] line of the customer pocket [accountId].
     * A synthetic-only producer is bound to configured (account, type) pairs, and its type must name
     * the side it records; without any pair it may record nothing.
     */
    fun mayRecord(producer: RecordOnlyProducer, accountId: UUID, type: TransactionType, side: PocketSide): Boolean =
        !producer.syntheticOnly
}
