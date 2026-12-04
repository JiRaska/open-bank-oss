// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.domain.reconcile

/**
 * The invariant behind #17802: every posting to a customer pocket has a customer-facing transaction.
 * A posting whose transaction id is not among the pocket's COMPLETED transactions (same currency) is
 * "unbacked": it moves the booked balance, but the statement (ADR-0035, entries from
 * transaction-service) cannot list it, so the period can never reconcile.
 *
 * Ids compare case-insensitively (UUID text from two services). Pure; no framework imports.
 */
object UnbackedPostings {
    fun <P> find(postings: List<P>, transactionIdOf: (P) -> String, backingIds: Set<String>): List<P> {
        val backed = backingIds.mapTo(HashSet()) { it.lowercase() }
        return postings.filterNot { transactionIdOf(it).lowercase() in backed }
    }
}
