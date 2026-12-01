// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.port.`in`

import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionType
import java.math.BigDecimal
import java.util.UUID

/** Which side of the customer pocket's deposit-control line the journal booked. */
enum class PocketSide { DEBIT, CREDIT }

/**
 * ADR-0392: record a COMPLETED transaction for a journal the [producer] already posted.
 * [producer] comes from the verified caller identity, never from the request body.
 */
data class RecordOnlyTransactionCommand(
    val producer: RecordOnlyProducer,
    val transactionId: UUID,
    val journalId: UUID,
    val accountId: UUID,
    val side: PocketSide,
    val amount: BigDecimal,
    val currencyCode: String,
    val type: TransactionType,
    val description: String,
)

/** [created] is false when an identical replay returned the existing row. */
data class RecordOnlyResult(val transaction: Transaction, val created: Boolean)

interface RecordOnlyTransactionUseCase {
    suspend fun record(command: RecordOnlyTransactionCommand): RecordOnlyResult
}
