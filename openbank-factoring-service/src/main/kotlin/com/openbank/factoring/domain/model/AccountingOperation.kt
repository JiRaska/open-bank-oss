// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.domain.model

import java.time.LocalDate

/** Durable description of exactly one external accounting operation. */
data class AccountingOperation(
    val id: String,
    val kind: AccountingKind,
    val aggregateId: String,
    val receivableId: String,
    val amount: Money,
    val actor: String,
    val entryDate: LocalDate,
    val transactionId: String,
    val idempotencyKey: String,
    val status: AccountingStatus = AccountingStatus.PENDING,
    val journalId: String? = null,
    val recordOnlyId: String? = null,
    val failure: String? = null,
)

enum class AccountingKind { FUNDING, COLLECTION, CREDIT_NOTE, RECOURSE, RESERVE_RELEASE }
enum class AccountingStatus { PENDING, POSTED, RECORDED, FAILED }
