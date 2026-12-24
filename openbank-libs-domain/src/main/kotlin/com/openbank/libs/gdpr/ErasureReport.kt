// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.gdpr

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What a service did with one dataset when a party was erased (GDPR Art. 17, ADR-0118). */
enum class ErasureAction {
    /** Rows deleted. */
    ERASED,

    /** Rows kept without anything that leads back to the person. */
    ANONYMISED,

    /** Kept under a decided legal basis until [ErasureItem.retainUntil], or for its stated period. */
    RETAINED,

    /** Kept because nobody has decided how long it may be kept. An open owner decision, never a final state. */
    RETAINED_PENDING_DECISION,

    /** The service looked and holds nothing about the party. */
    NOTHING_HELD,
}

/**
 * One dataset of one service. [basis] cites the decision (an ADR or a service document) that allows
 * keeping the rows, or names the decision that is missing. It never carries personal data.
 */
data class ErasureItem(
    val dataset: String,
    val action: ErasureAction,
    val records: Long,
    val basis: String? = null,
    val retainUntil: LocalDate? = null,
) {
    init {
        require(dataset.isNotBlank()) { "an erasure item names its dataset" }
        require(records >= 0) { "records cannot be negative" }
        val retained = action == ErasureAction.RETAINED || action == ErasureAction.RETAINED_PENDING_DECISION
        require(!retained || !basis.isNullOrBlank()) { "retained data needs a basis: $dataset" }
        require(retainUntil == null || action == ErasureAction.RETAINED) { "only retained data has an end date" }
    }
}

/**
 * A service's answer to one `PARTY_ERASED`. [erasedAt] is copied from the event, so party-service can
 * tell the answer to this erasure from the answer to an earlier one.
 */
data class ErasureReport(
    val service: String,
    val partyId: UUID,
    val erasedAt: Instant,
    val reportedAt: Instant,
    val items: List<ErasureItem>,
) {
    init {
        require(items.isNotEmpty()) { "an erasure report without items would read as done: $service" }
    }
}
