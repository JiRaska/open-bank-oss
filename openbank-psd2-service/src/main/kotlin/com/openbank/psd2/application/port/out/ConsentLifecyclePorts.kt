// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.port.out

import com.openbank.psd2.application.port.`in`.ScaStatusOb
import com.openbank.psd2.domain.model.Initiation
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

    /** Raises the challenge for exactly this payment, or returns the one that is still open. */
    suspend fun requestPaymentApproval(initiation: Initiation): UUID

    suspend fun spendPaymentApproval(challengeId: UUID, initiation: Initiation): PsuDecision
}

/** One request to a PSU by a third party. [consentId] is null while the consent is being created. */
data class ApprovalRequest(val tppId: String, val partyId: String, val consentId: String? = null)

/** Which challenges were raised for a consent. The approval itself lives in sca-service. */
interface ConsentAuthorisationStore {
    /**
     * Counts one more request to the PSU, atomically and before they are asked. Null when the third party
     * has already asked as often in 24 hours as it may, for this consent or for this PSU.
     */
    suspend fun reserve(request: ApprovalRequest): UUID?

    suspend fun attach(reservation: UUID, consentId: String, challengeId: UUID)

    /** Only when no approval was requested: once it was, the PSU may have been asked. */
    suspend fun release(reservation: UUID)

    /** Newest first. */
    suspend fun of(consentId: String): List<UUID>
}
