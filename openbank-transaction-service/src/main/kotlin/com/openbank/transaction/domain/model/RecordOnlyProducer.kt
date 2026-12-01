// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.domain.model

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/**
 * ADR-0392: the services that post a customer-pocket journal themselves and record it here.
 *
 * Closed on purpose. The producer is never read from the request body: it is derived from the
 * caller's verified Keycloak client id, so a producer cannot claim another producer's postings.
 * [label] is also the bounded `producer` label of `openbank_record_only_failures_total`.
 */
enum class RecordOnlyProducer(
    val label: String,
    val clientId: String,
    /** The only transaction types this producer may record (security review, ADR-0392). */
    val allowedTypes: Set<TransactionType>,
) {

    /** Capitalization journals. */
    INTEREST("interest", "openbank-interest", setOf(TransactionType.INTEREST)),

    /** Fee journals, and the reversal journal billing posts when a fee is reversed (refund to the pocket). */
    BILLING("billing", "openbank-billing", setOf(TransactionType.FEE, TransactionType.REVERSAL)),

    /**
     * Settlement journals move money from the payer's pocket to the payee's pocket inside the bank
     * (SettlementJournalFactory: one deposit-control leg per party). TRANSFER is the existing type
     * for an account-to-account movement that never leaves the ledger, so each pocket's leg is a
     * TRANSFER; settlement never records interest, fees or reversals.
     */
    SETTLEMENT("settlement", "openbank-settlement", setOf(TransactionType.TRANSFER)),
    ;

    /** The principal the ledger stamps as a journal's `origin.submitter` when this producer posts it. */
    val ledgerSubmitter: String get() = "service-account-$clientId"

    companion object {
        fun ofClientId(clientId: String?): RecordOnlyProducer? = entries.firstOrNull { it.clientId == clientId }
        fun ofPersisted(value: String): RecordOnlyProducer = entries.first { it.name == value }
    }
}

/**
 * Bounded `reason` label of `openbank_record_only_failures_total` (ADR-0392 3a), and the typed
 * error code the caller receives (ADR-0326): `RECORD_ONLY_<NAME>`. Retryable reasons are
 * UNAVAILABLE (503 + Retry-After); a mismatch is RULE_VIOLATION (422); conflicts are CONFLICT (409).
 */
enum class RecordOnlyFailureReason(
    val label: String,
    override val category: ErrorCategory,
    override val title: String,
) : ErrorCode {
    /** Ledger answered 404: the journal is not visible yet. Retryable. */
    JOURNAL_NOT_FOUND("journal_not_found", ErrorCategory.UNAVAILABLE, "The journal is not visible in the ledger yet"),

    /** Journal exists but is still PENDING. Retryable. */
    JOURNAL_NOT_POSTED("journal_not_posted", ErrorCategory.UNAVAILABLE, "The journal is not posted yet"),

    /** Ledger 5xx, timeout or transport failure. Retryable. */
    LEDGER_UNAVAILABLE("ledger_unavailable", ErrorCategory.UNAVAILABLE, "The ledger could not be read"),

    /** Journal found, facts differ (transactionId, pocket line, status REVERSED). Terminal. */
    LEDGER_MISMATCH("ledger_mismatch", ErrorCategory.RULE_VIOLATION, "The journal does not match the request"),

    /** The transactionId is already recorded by ANOTHER producer. Terminal. */
    PRODUCER_CONFLICT("producer_conflict", ErrorCategory.CONFLICT, "The transaction id belongs to another producer"),

    /** The journal's ledger origin names another poster (or none, once origin is required). Terminal. */
    JOURNAL_NOT_OWNED("journal_not_owned", ErrorCategory.RULE_VIOLATION, "The journal was not posted by this producer"),

    /**
     * NOT a refusal: the journal carries no origin and origin is not yet required, so the record is
     * accepted and only counted. Never thrown; its category is nominal.
     */
    JOURNAL_ORIGIN_MISSING("journal_origin_missing", ErrorCategory.RULE_VIOLATION, "The journal carries no origin"),

    /** The producer asked for a transaction type it is not allowed to record. Terminal. */
    TYPE_NOT_ALLOWED(
        "type_not_allowed",
        ErrorCategory.RULE_VIOLATION,
        "The producer may not record this transaction type",
    ),

    /** Same producer replayed the id with different facts, or the id is a non-record-only row. Terminal. */
    FACT_MISMATCH("fact_mismatch", ErrorCategory.CONFLICT, "The transaction id is recorded with different facts"),
    ;

    override val code: String get() = "RECORD_ONLY_$name"
}
