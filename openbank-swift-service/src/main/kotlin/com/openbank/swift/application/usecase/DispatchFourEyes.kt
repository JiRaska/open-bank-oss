// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.governance.MakerCheckerViolation
import com.openbank.libs.governance.Proposal
import com.openbank.libs.governance.StaffIdentity
import com.openbank.swift.domain.model.DispatchResolution
import com.openbank.swift.domain.model.SwiftMessage
import java.time.Instant

/**
 * The person behind [actor]. The policy refuses machines too; this keeps the two people real if the policy is
 * ever only advisory. An account whose token names no person is refused, because nobody could tell later
 * whether the two accounts of a resolution belong to one person.
 */
internal fun requirePerson(actor: StaffIdentity): String {
    if (isMachine(actor.account)) throw ResourceConflictException("Only a named person can resolve a held message")
    return actor.person
        ?: throw ResourceConflictException("The account carries no person id, so it cannot resolve a held message")
}

/**
 * [decider] must be another person than the one who proposed and the one who created the message (ADR-0374
 * point 12), whichever accounts they use. The rest of the rule is the fleet's: [Proposal.approveBy] also asks
 * for a person id and a second factor. It applies to a refusal as well, so approving and declining are alike.
 */
internal fun requireAnotherPerson(
    decider: StaffIdentity,
    proposed: DispatchResolution,
    message: SwiftMessage,
    now: Instant,
) {
    val samePerson = decider.person != null &&
        decider.person in listOf(proposed.proposedByPerson, message.createdByPerson)
    if (samePerson || decider.account in listOf(proposed.proposedBy, message.createdBy)) {
        throw SelfApprovalNotAllowedException(decider.account)
    }
    requireKnownCreator(message)
    try {
        Proposal(
            id = proposed.id.toString(),
            action = proposed.answer,
            proposedBy = proposed.proposedBy,
            proposedAt = proposed.proposedAt,
            proposerPersonId = proposed.proposedByPerson,
        ).approveBy(decider, now, conflictedPersons = setOfNotNull(message.createdByPerson))
    } catch (ex: MakerCheckerViolation) {
        throw ResourceConflictException(ex.message ?: "four-eyes refused", cause = ex)
    }
}

/** Without the person who created the message nobody can say that the decider is another one. */
private fun requireKnownCreator(message: SwiftMessage) {
    val creator = message.createdBy
    val known = message.createdByPerson != null || (creator != null && isMachine(creator))
    if (!known) {
        throw ResourceConflictException(
            "The person who created the message is not known, so it cannot be resolved here; follow the runbook",
        )
    }
}

private fun isMachine(account: String): Boolean = account.isBlank() || MACHINE_PREFIXES.any { account.startsWith(it) }

private val MACHINE_PREFIXES = listOf("service-account-", "agent:")
