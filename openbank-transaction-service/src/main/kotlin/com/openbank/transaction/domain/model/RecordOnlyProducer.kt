// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.domain.model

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
    ;

    companion object {
        fun ofClientId(clientId: String?): RecordOnlyProducer? = entries.firstOrNull { it.clientId == clientId }
        fun ofPersisted(value: String): RecordOnlyProducer = entries.first { it.name == value }
    }
}

/** Bounded `reason` label of `openbank_record_only_failures_total` (ADR-0392 3a). */
enum class RecordOnlyFailureReason(val label: String, val retryable: Boolean) {
    /** Ledger answered 404: the journal is not visible yet. Retryable. */
    JOURNAL_NOT_FOUND("journal_not_found", true),

    /** Journal exists but is still PENDING. Retryable. */
    JOURNAL_NOT_POSTED("journal_not_posted", true),

    /** Ledger 5xx, timeout or transport failure. Retryable. */
    LEDGER_UNAVAILABLE("ledger_unavailable", true),

    /** Journal found, facts differ (transactionId, pocket line, status REVERSED). Terminal. */
    JOURNAL_MISMATCH("journal_mismatch", false),

    /** The transactionId is already recorded by ANOTHER producer. Terminal. */
    PRODUCER_CONFLICT("producer_conflict", false),

    /** Same producer replayed the id with different facts, or the id is a non-record-only row. Terminal. */
    FACT_CONFLICT("fact_conflict", false),
}
