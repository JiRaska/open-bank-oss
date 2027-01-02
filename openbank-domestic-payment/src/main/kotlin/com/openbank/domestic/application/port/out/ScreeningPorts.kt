// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.out

import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.ScreeningRole
import java.time.Instant
import java.util.UUID

/** Raised when the sanctions service cannot be reached — the gate fails closed (ADR-0032 §C). */
class ScreeningUnavailableException(cause: Throwable) :
    RuntimeException("Sanctions screening is unavailable; payment held", cause)

/**
 * Outbound port to the sanctions service's synchronous screen
 * (`POST /api/v1/sanctions/screen`). The adapter maps the remote `SanctionsCheck` onto the local
 * [ScreenedName] and throws [ScreeningUnavailableException] if the service is unreachable so the
 * use-case can hold the payment rather than release it un-screened.
 */
interface SanctionsScreeningPort {
    suspend fun screen(name: String, role: ScreeningRole, idempotencyKey: String): ScreenedName
}

/**
 * The [result] of one screened name and the list entries behind it ([matches]). With [truncated] true its
 * match list is incomplete.
 */
data class ScreenedName(
    val result: ScreeningResult,
    val truncated: Boolean? = null,
    val matches: List<ListMatch> = emptyList(),
    /** When sanctions-service made this screening. It may be earlier than the request. */
    val checkedAt: Instant? = null,
)

/** One entry of a sanctions list that a name matched, as sanctions-service reports it. */
data class ListMatch(val listType: String?, val entryId: String?, val name: String?, val score: Double?)

/** Risk grading of an opened AML case, mirrors aml-service `AmlRiskLevel`. */
/** Everything the use-case knows at the payment boundary to open an AML case. */
data class OpenAmlCaseCommand(
    val idempotencyKey: String,
    val paymentId: UUID,
    val debtorAccountId: UUID,
    val customerReference: String,
    val riskLevel: AmlCaseSeverity,
    val alertCode: String,
    val alertDetail: String?,
    val matchedEntity: String?,
)

/**
 * Outbound port to the aml-service case store (`POST /api/v1/aml/cases`, idempotent on the
 * Idempotency-Key header). Opening a case is best-effort follow-up signalling — it must never change
 * the screening verdict already rendered.
 */
interface AmlCasePort {
    suspend fun openCase(command: OpenAmlCaseCommand)
}
