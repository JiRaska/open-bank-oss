// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess

/**
 * Who took one step of a two-person decision: the [username] people read, and the verified token
 * `sub`, which stays the same when an account is renamed. [sub] is null for a step recorded before
 * it was stored, and for a caller whose token carries none; such a step can never complete a
 * two-person decision.
 */
data class StaffPerson(val username: String, val sub: String?) {
    val identified: Boolean get() = !sub.isNullOrBlank()

    /** The same person when EITHER identifier matches. */
    fun matches(other: StaffPerson): Boolean = username == other.username || (identified && sub == other.sub)
}
