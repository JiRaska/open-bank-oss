// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.domain.model

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode
import com.openbank.libs.domain.error.PlatformErrorCode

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
    /**
     * True for a producer admitted for synthetic data only. Its journal must carry a ledger origin
     * (whatever the global require-journal-origin flag says) and be marked synthetic by the ledger.
     */
    val syntheticOnly: Boolean = false,
) {
    /** Capitalization journals. */
    INTEREST("interest", "openbank-interest", setOf(TransactionType.INTEREST)),

    /** Fee journals, and the reversal journal billing posts when a fee is reversed (refund to the pocket). */
    BILLING("billing", "openbank-billing", setOf(TransactionType.FEE, TransactionType.REVERSAL)),

    /** Factoring advances (credit to the seller pocket) and debtor collections (debit of the debtor pocket). */
    FACTORING(
        "factoring",
        "openbank-factoring",
        setOf(TransactionType.CREDIT, TransactionType.DEBIT),
        syntheticOnly = true,
    ),

    // SETTLEMENT is deliberately NOT a producer yet (deferred to #17837). settlement-service posts
    // ONE journal per settlement (SettlementJournalFactory) whose transactionId is the settlementId
    // and which carries TWO customer-pocket legs (payer DEBIT, payee CREDIT). Record-only requires
    // command.transactionId == journal.transactionId and the id is globally unique (V26), so the
    // second leg would always be refused fact_mismatch. It needs a per-leg id scheme first; until
    // then the settlement client id resolves to no producer and is 403 like any other caller.
    ;

    /** The principal the ledger stamps as a journal's `origin.submitter` when this producer posts it. */
    fun ledgerSubmitter(): String = "service-account-$clientId"

    companion object {
        fun ofClientId(clientId: String?): RecordOnlyProducer? = entries.firstOrNull { it.clientId == clientId }
        fun ofPersisted(value: String): RecordOnlyProducer = entries.first { it.name == value }
    }
}

/**
 * Bounded `reason` label of `openbank_record_only_failures_total` (ADR-0392 3a). Each reason maps
 * to the typed error code the caller receives (ADR-0326), a [RecordOnlyErrorCode] or, for our own
 * configuration fault, the shared SERVICE_UNAVAILABLE; the one
 * non-refusal reason (JOURNAL_ORIGIN_MISSING) has no error code because it is never thrown. Retryable reasons
 * are UNAVAILABLE (503 + Retry-After); mismatches are RULE_VIOLATION (422); conflicts CONFLICT (409).
 */
enum class RecordOnlyFailureReason(val label: String, val errorCode: ErrorCode?) {
    /** Ledger answered 404: the journal is not visible yet. Retryable. */
    JOURNAL_NOT_FOUND("journal_not_found", RecordOnlyErrorCode.RECORD_ONLY_JOURNAL_NOT_FOUND),

    /** Journal exists but is still PENDING. Retryable. */
    JOURNAL_NOT_POSTED("journal_not_posted", RecordOnlyErrorCode.RECORD_ONLY_JOURNAL_NOT_POSTED),

    /** Ledger 5xx, timeout or transport failure. Retryable. */
    LEDGER_UNAVAILABLE("ledger_unavailable", RecordOnlyErrorCode.RECORD_ONLY_LEDGER_UNAVAILABLE),

    /** What the producer may record is missing or malformed in our configuration. Retryable. */
    PRODUCER_NOT_CONFIGURED("producer_not_configured", PlatformErrorCode.SERVICE_UNAVAILABLE),

    /** Journal found, facts differ (transactionId, pocket line, status REVERSED, or not synthetic). Terminal. */
    LEDGER_MISMATCH("ledger_mismatch", RecordOnlyErrorCode.RECORD_ONLY_LEDGER_MISMATCH),

    /** The transactionId is already recorded by ANOTHER producer. Terminal. */
    PRODUCER_CONFLICT("producer_conflict", RecordOnlyErrorCode.RECORD_ONLY_PRODUCER_CONFLICT),

    /** The journal's ledger origin names another poster (or none, once origin is required). Terminal. */
    JOURNAL_NOT_OWNED("journal_not_owned", RecordOnlyErrorCode.RECORD_ONLY_JOURNAL_NOT_OWNED),

    /**
     * NOT a refusal: the journal carries no origin and origin is not yet required, so the record is
     * accepted and only counted. Never thrown, so it is a metric label only and no wire error code.
     */
    JOURNAL_ORIGIN_MISSING("journal_origin_missing", null),

    /** The producer asked for a transaction type it is not allowed to record. Terminal. */
    TYPE_NOT_ALLOWED("type_not_allowed", RecordOnlyErrorCode.RECORD_ONLY_TYPE_NOT_ALLOWED),

    /** Same producer replayed the id with different facts, or the id is a non-record-only row. Terminal. */
    FACT_MISMATCH("fact_mismatch", RecordOnlyErrorCode.RECORD_ONLY_FACT_MISMATCH),
    ;

    /** True for every reason that is answered as an error; false for the counted-only one. */
    val isRefusal: Boolean get() = errorCode != null
    val category: ErrorCategory get() = refusalCode().category
    val title: String get() = refusalCode().title
    val retryable: Boolean get() = refusalCode().retryable

    fun refusalCode(): ErrorCode = checkNotNull(errorCode) { "$name is counted, never thrown" }
}

/** The fleet error-code catalogue entries for record-only refusals (ADR-0326): the wire code is the name. */
enum class RecordOnlyErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    RECORD_ONLY_JOURNAL_NOT_FOUND(ErrorCategory.UNAVAILABLE, "The journal is not visible in the ledger yet"),
    RECORD_ONLY_JOURNAL_NOT_POSTED(ErrorCategory.UNAVAILABLE, "The journal is not posted yet"),
    RECORD_ONLY_LEDGER_UNAVAILABLE(ErrorCategory.UNAVAILABLE, "The ledger could not be read"),
    RECORD_ONLY_LEDGER_MISMATCH(ErrorCategory.RULE_VIOLATION, "The journal does not match the request"),
    RECORD_ONLY_PRODUCER_CONFLICT(ErrorCategory.CONFLICT, "The transaction id belongs to another producer"),
    RECORD_ONLY_JOURNAL_NOT_OWNED(ErrorCategory.RULE_VIOLATION, "The journal was not posted by this producer"),
    RECORD_ONLY_TYPE_NOT_ALLOWED(ErrorCategory.RULE_VIOLATION, "The producer may not record this transaction type"),
    RECORD_ONLY_FACT_MISMATCH(ErrorCategory.CONFLICT, "The transaction id is recorded with different facts"),
    ;

    override val code: String get() = name
}
