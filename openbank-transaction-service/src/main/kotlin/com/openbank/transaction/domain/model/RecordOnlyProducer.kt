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
enum class RecordOnlyProducer(val label: String, val clientId: String) {
    INTEREST("interest", "openbank-interest"),
    BILLING("billing", "openbank-billing"),
    SETTLEMENT("settlement", "openbank-settlement"),
    ;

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

    /** Same producer replayed the id with different facts, or the id is a non-record-only row. Terminal. */
    FACT_MISMATCH("fact_mismatch", ErrorCategory.CONFLICT, "The transaction id is recorded with different facts"),
    ;

    override val code: String get() = "RECORD_ONLY_$name"
}
