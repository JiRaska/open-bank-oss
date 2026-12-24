// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.port.out

import com.openbank.psd2.application.port.`in`.ScaStatusOb
import java.time.LocalDate
import java.util.UUID

/** What a third party asks consent-service to record; it stays PENDING_SCA until the PSU approves it. */
data class NewConsent(
    val partyId: String,
    val granteeId: String,
    val granteeName: String,
    val scopes: Set<String>,
    val accountIbans: List<String>,
    val validUntil: LocalDate,
    val redirectUri: String?,
    /** consent-service's idempotency key: a retry with the same one returns the same consent. */
    val requestId: String,
)

/** How the PSU decided a challenge, as far as sca-service can say. */
enum class PsuDecision(val scaStatus: ScaStatusOb) {
    /** Approved, and spent by this very call. */
    APPROVED(ScaStatusOb.FINALISED),

    /** Spent before, or signed for something else: sca-service answers both alike, so it proves nothing. */
    NOT_SPENDABLE(ScaStatusOb.FINALISED),
    PENDING(ScaStatusOb.STARTED),
    REFUSED(ScaStatusOb.FAILED),
    EXPIRED(ScaStatusOb.FAILED),
}

/** Outbound port to sca-service: asks the PSU on their own enrolled device (decoupled, ADR-0021). */
interface PsuApprovalClient {
    /** Raises the challenge for exactly this consent, or returns the one that is still open. */
    suspend fun requestConsentApproval(partyId: String, consentId: String): UUID

    /** Asks for the decision and, when it is an approval, spends the challenge on this consent. */
    suspend fun spendConsentApproval(challengeId: UUID, partyId: String, consentId: String): PsuDecision
}

/** Which challenges were raised for a consent. The approval itself lives in sca-service. */
interface ConsentAuthorisationStore {
    suspend fun add(consentId: String, challengeId: UUID)

    /** Newest first. */
    suspend fun of(consentId: String): List<UUID>
}
