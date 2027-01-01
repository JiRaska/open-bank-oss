// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model.protectedaccount

/**
 * The staff member taking a step: the [username] people read, and the verified token `sub`, which
 * stays the same when an account is renamed. Both are required, so no new step lacks either.
 */
data class StaffActor(val username: String, val subject: String) {
    init {
        require(username.isNotBlank()) { "staff username is required" }
        require(subject.isNotBlank()) { "staff token subject is required" }
    }
}

/**
 * Token `sub` of everyone who took a step on a request, next to the usernames the request shows.
 * Null = no such step, or a step recorded before V50. A two-person decision that rests on a step
 * without a `sub` is refused; the step has to be taken again (see [ProtectedAccountRequest]).
 */
data class StaffSubjects(
    val noticeRecorder: String? = null,
    val proposer: String? = null,
    val approver: String? = null,
    val withdrawalRequester: String? = null,
    val withdrawalConfirmer: String? = null,
    val redesignationRequester: String? = null,
    val designationRecorder: String? = null,
    val redesignationConfirmer: String? = null,
    /** USERNAME of who first recorded a notice, or issued a call, that was then taken again for want of a `sub`. */
    val supersededNoticeRecorder: String? = null,
    val supersededRedesignationRequester: String? = null,
)

/** An earlier step the acting person must not have taken: who took it, and [why] that matters. */
internal class EarlierStep(
    private val username: String?,
    private val subject: String?,
    val why: String,
    /** Taken again since by an identified person: still excludes who took it first, by username. */
    private val superseded: Boolean = false,
) {
    /** The same person when EITHER identifier matches. */
    fun takenBy(actor: StaffActor): Boolean =
        username != null && (username == actor.username || subject == actor.subject)

    /** The step was taken, but not by anyone the token `sub` can tell apart. */
    val unidentified: Boolean get() = !superseded && username != null && subject == null
}
