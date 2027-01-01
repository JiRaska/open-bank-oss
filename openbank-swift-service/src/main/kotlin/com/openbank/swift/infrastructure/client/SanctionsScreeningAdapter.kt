// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.client

import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.ScreeningRole
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.swift.application.port.out.ListMatch
import com.openbank.swift.application.port.out.SanctionsScreeningPort
import com.openbank.swift.application.port.out.ScreenedName
import com.openbank.swift.application.port.out.ScreeningUnavailableException
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.inject.RestClient
import kotlin.coroutines.cancellation.CancellationException

/**
 * Resilient, fail-closed adapter over [SanctionsServiceClient] (ADR-0032 §C/§D). Transport faults are
 * retried and circuit-broken like the other inter-service adapters; once they are exhausted (or the
 * breaker is open) the raw failure is mapped to [ScreeningUnavailableException] so the use-case holds
 * the payment rather than releasing it un-screened. A sanctions *hit* is a normal 2xx response, not a
 * failure, and flows through as a [ScreenedName] with every entry it matched.
 */
@ApplicationScoped
class SanctionsScreeningAdapter(@RestClient private val client: SanctionsServiceClient) : SanctionsScreeningPort {

    @Inject
    lateinit var self: SanctionsScreeningAdapter

    @Suppress("TooGenericExceptionCaught")
    override suspend fun screen(name: String, role: ScreeningRole, idempotencyKey: String): ScreenedName = try {
        self.screenWithResilience(name, role, idempotencyKey)
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: Exception) {
        throw ScreeningUnavailableException(ex)
    }

    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "Keyed sanctions checks allow two retries with a 5s timeout")
    @CircuitBreaker(requestVolumeThreshold = 4, failureRatio = 0.5, delay = 10_000, successThreshold = 2)
    @Retry(maxRetries = 2, delay = 300, jitter = 150, retryOn = [Exception::class])
    @Timeout(CALL_TIMEOUT_MS)
    open suspend fun screenWithResilience(name: String, role: ScreeningRole, idempotencyKey: String): ScreenedName {
        val response = client.screen(
            ScreenRequest(idempotencyKey = idempotencyKey, entityType = ENTITY_TYPE, name = name),
        ).awaitSuspending()
        return ScreenedName(
            result = ScreeningResult(
                subject = name,
                role = role,
                status = mapStatus(response.status),
                score = response.overallScore ?: 0.0,
                matchedEntity = response.matches.firstOrNull()?.matchedName,
            ),
            matches = response.matches.map { ListMatch(it.listType, it.matchedId, it.matchedName, it.matchScore) },
            truncated = response.truncated,
        )
    }

    /** Unknown / null statuses are ESCALATED, never silently CLEAR (shared parser, ADR-0353 D5). */
    private fun mapStatus(remote: String?): ScreeningMatchStatus =
        ScreeningMatchStatus.fromWire(remote?.takeIf { it == it.trim() })

    private companion object {
        const val CALL_TIMEOUT_MS = 5_000L

        // Sanctions matching is name-based; entityType is informational. See ADR-0032 scope note.
        const val ENTITY_TYPE = "INDIVIDUAL"
    }
}
