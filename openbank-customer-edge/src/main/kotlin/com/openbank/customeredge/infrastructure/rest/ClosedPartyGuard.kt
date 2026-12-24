// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.logging.Log
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The one place the edge honours the CLOSED party status. [ClosedPartyFilter] asks it for every
 * request that carries a customer token, and `WebAuthnResource` before it hands out a session.
 * A merge is followed first, so the status is the surviving party's.
 *
 * Only CLOSED refuses. A party that is still being onboarded (PENDING_KYC), was rejected or
 * expired (SUSPENDED), or does not exist yet (404 before `POST /onboarding/register`) passes.
 *
 * ## Caching
 *
 * In-process, per replica. CLOSED is terminal, so it is kept until the cache overflows. Any other
 * answer is kept for five minutes, which is how long a replica may still serve a party that has
 * just been closed.
 *
 * ## Failure behaviour: fail-open, deliberately
 *
 * When party-service cannot answer, the request goes on, as it does in [PartyMergeResolver]:
 * failing closed would lock out every customer. Each failed lookup is counted and logged without
 * the party id, and is not repeated for the same party for thirty seconds.
 */
@ApplicationScoped
class ClosedPartyGuard(
    private val upstream: UpstreamClient,
    private val merges: PartyMergeResolver,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    private val metrics: MeterRegistry,
    @ConfigProperty(name = "openbank.edge.party-service-url")
    private val partyServiceUrl: String,
) {

    private data class Entry(val closed: Boolean, val expiresAt: Instant)

    private val cache = ConcurrentHashMap<UUID, Entry>()

    /** The refusal for [claimedPartyId], or null when the request may go on. */
    fun refusalFor(claimedPartyId: String?): Response? {
        val claimed = claimedPartyId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
        if (!isClosed(merges.resolve(claimed))) return null
        metrics.counter(REFUSED_COUNTER).increment()
        return Response.status(Response.Status.FORBIDDEN)
            .type(MediaType.APPLICATION_JSON)
            .entity(mapOf("code" to REFUSAL_CODE, "message" to "This service is not available."))
            .build()
    }

    private fun isClosed(party: UUID): Boolean {
        val now = Instant.now(clock)
        cache[party]?.takeIf { it.expiresAt.isAfter(now) }?.let { return it.closed }
        val status = readStatus(party)
        val closed = status == CLOSED_STATUS
        val expiresAt = when {
            closed -> Instant.MAX
            status == null -> now.plusSeconds(FAILED_TTL_SECONDS)
            else -> now.plusSeconds(OPEN_TTL_SECONDS)
        }
        if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
        cache[party] = Entry(closed, expiresAt)
        return closed
    }

    /** The party's status, [NO_PARTY] when there is none, or null when it could not be read. */
    @Suppress("TooGenericExceptionCaught") // hot path: no upstream failure may reach the caller
    private fun readStatus(party: UUID): String? {
        val status = try {
            val response = upstream.get("$partyServiceUrl/api/v1/parties/$party", party.toString())
            when (response.status) {
                Response.Status.OK.statusCode ->
                    objectMapper.readTree(response.entity?.toString().orEmpty())
                        .path("status").asText("").takeIf { it.isNotBlank() }
                Response.Status.NOT_FOUND.statusCode -> NO_PARTY
                else -> null
            }
        } catch (e: Exception) {
            Log.debugf("party status lookup failed (%s)", e.javaClass.simpleName)
            null
        }
        if (status == null) {
            metrics.counter(LOOKUP_FAILED_COUNTER).increment()
            Log.warn("party status could not be read; the request goes on without the closed-party check")
        }
        return status
    }

    companion object {
        const val REFUSAL_CODE = "SERVICE_NOT_AVAILABLE"
        const val REFUSED_COUNTER = "openbank.edge.closed.party.refused"
        const val LOOKUP_FAILED_COUNTER = "openbank.edge.closed.party.lookup.failed"
        private const val CLOSED_STATUS = "CLOSED"
        private const val NO_PARTY = "NO_PARTY"
        private const val OPEN_TTL_SECONDS = 300L
        private const val FAILED_TTL_SECONDS = 30L
        private const val MAX_CACHE_ENTRIES = 50_000
    }
}
