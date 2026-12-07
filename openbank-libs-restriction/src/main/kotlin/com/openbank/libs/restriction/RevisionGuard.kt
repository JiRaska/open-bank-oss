// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.restriction

/**
 * A complete snapshot carrying a producer-assigned monotonic revision. [identity] is what a
 * higher revision may never change; everything else may change only with a higher revision.
 */
interface Revisioned<I> {
    val identity: I
    val revision: Long
}

/** Explicit outcome: a stale or duplicate delivery must never be reported as applied. */
enum class RevisionOutcome { APPLY, DUPLICATE, STALE, CONFLICT }

/**
 * Replay fence for complete snapshots. Pure: the caller loads the stored snapshot and persists the
 * accepted one in ONE serialized transaction. Gaps are allowed (every message is complete); an
 * older revision never undoes a newer one; equal revision with different content is a CONFLICT.
 *
 * Generic on purpose: the legal-effect revision (openbank-libs-legal) follows the same protocol.
 * It lives here until it is lifted into the platform kernel, so this PR does not rebuild the fleet.
 */
object RevisionGuard {
    fun <I, T : Revisioned<I>> evaluate(current: T?, incoming: T): RevisionOutcome = when {
        current == null -> RevisionOutcome.APPLY
        current.identity != incoming.identity -> RevisionOutcome.CONFLICT
        incoming.revision < current.revision -> RevisionOutcome.STALE
        incoming.revision > current.revision -> RevisionOutcome.APPLY
        incoming == current -> RevisionOutcome.DUPLICATE
        else -> RevisionOutcome.CONFLICT
    }
}
