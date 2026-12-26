// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import io.quarkus.logging.Log
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Follows ADR-0179's `merged_into` pointer so a customer whose party was merged away keeps
 * seeing their own banking data.
 *
 * ## What this fixes
 *
 * A party merge retires the duplicate (`PartyStatus.MERGED` + `merged_into` -> the survivor) and
 * moves nothing else: the Keycloak user of the retired party still carries `party_id = <loser>`
 * in its token, and every customer-edge route keys off that claim. Before this resolver, a merged
 * customer signing in got the retired identity everywhere — an empty account list, no loans, no
 * KYC case, and a profile reading `status: MERGED` — while the survivor's data sat one pointer
 * away that nothing followed.
 *
 * ## Where it sits
 *
 * At the single identity chokepoint (`CustomerEdgeResource.customer()`), so every downstream
 * proxy call is made with the surviving id. Resolving here rather than per-route is the point:
 * there are ~86 routes and they all take the party id from the same place.
 *
 * ## Why a synchronous read and not the event
 *
 * party-service publishes `PARTY_MERGED` on `openbank.party.events`, but customer-edge's
 * `party-events-in` channel is bound to pid's `party.events` topic and has no KafkaUser/mTLS
 * identity in the cluster (see application.yaml). An event-driven redirect map here would be
 * code that never runs. party-service's own REST read is the source of truth and is reachable.
 *
 * ## Failure behaviour: fail-OPEN, deliberately
 *
 * This is on the hot path of every authenticated customer request. If party-service is
 * unreachable, slow, or answers something unexpected, [resolve] returns the claimed id unchanged
 * — i.e. exactly today's behaviour. A merge is not honoured for the duration of the outage; the
 * app does not break. Failing closed here would take the whole customer app down whenever
 * party-service is down, to protect a state (a merged party) that is rare by construction.
 *
 * ## Security note
 *
 * Following the pointer grants the caller access to the SURVIVING party's data. That is the
 * intended meaning of a merge — the two rows are one human — but it means a wrongly-approved
 * merge is an account-takeover primitive. The gate on that is the merge endpoint itself:
 * `POST /api/v1/parties/{id}/merge` is `@Authorize(action = "party.merge")` and `party.merge` is
 * listed in `rules.yaml: four_eyes.actions`, so a merge needs a maker and a different checker.
 * This resolver adds no new authority of its own: it only reads a pointer that endpoint wrote.
 *
 * ## Caching
 *
 * In-process, per replica. A resolved merge is cached for a long time (a merge is irreversible —
 * there is no un-merge endpoint), a "not merged" answer for a short time so a fresh merge is
 * picked up without a redeploy. Bounded in size; on overflow the cache is cleared rather than
 * grown, since a cold cache only costs one upstream read per active customer.
 */
@ApplicationScoped
class PartyMergeResolver(
    private val upstream: UpstreamClient,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.edge.party-service-url")
    private val partyServiceUrl: String,
    // Kill switch. On by default: a merged customer is broken without it. Flip to false to fall
    // back to "the token's party id is used verbatim" without a rollback.
    @ConfigProperty(name = "openbank.edge.party-merge-follow-enabled", defaultValue = "true")
    private val followEnabled: Boolean,
) {

    /** [verified]: every hop was read and understood, so the answer is a fact and not a fallback. */
    private data class Entry(val survivor: UUID, val expiresAt: Instant, val verified: Boolean)

    private data class Walk(val survivor: UUID, val verified: Boolean)

    /** One read of a party: where it was merged to, and whether the read settled the question. */
    private data class Hop(val next: UUID?, val known: Boolean)

    private val cache = ConcurrentHashMap<UUID, Entry>()

    /**
     * Returns the party id [claimed] should be read as: the surviving party if [claimed] was
     * merged away (following a chain of merges to its end), otherwise [claimed] itself.
     *
     * Never throws — see the fail-open note on the class.
     */
    @Suppress("TooGenericExceptionCaught") // hot path: no upstream failure may reach the caller
    fun resolve(claimed: UUID): UUID {
        if (!followEnabled) return claimed
        val now = Instant.now(clock)
        cache[claimed]?.let { if (it.expiresAt.isAfter(now)) return it.survivor }
        val walked = try {
            walk(claimed)
        } catch (e: Exception) {
            Log.warnf(
                "party-merge resolve failed for %s (%s: %s) — using the claimed id unchanged",
                claimed,
                e.javaClass.simpleName,
                e.message,
            )
            return claimed
        }
        remember(claimed, walked, now)
        return walked.survivor
    }

    /**
     * Like [resolve], but reports failure instead of falling open: null when the surviving party
     * could not be established (party-service unreachable, an unreadable or contradictory answer, a
     * cyclic or over-long chain). For a caller that would otherwise state something false about the
     * customer from the retired party's data.
     *
     * It never answers from a cache entry that [resolve] wrote on a failed read, and it caches no
     * failure. With the kill switch off it still checks: an unmerged party is answered, a merged
     * one is null, because the caller may not follow the pointer and may not pretend it is absent.
     */
    @Suppress("TooGenericExceptionCaught") // any upstream failure is the same answer: not known
    fun resolveVerified(claimed: UUID): UUID? {
        val now = Instant.now(clock)
        val cached = cache[claimed]?.takeIf { it.verified && it.expiresAt.isAfter(now) }
        val survivor = cached?.survivor ?: try {
            walk(claimed).takeIf { it.verified }?.also { remember(claimed, it, now) }?.survivor
        } catch (e: Exception) {
            Log.warnf("party-merge verification failed (%s)", e.javaClass.simpleName)
            null
        }
        return survivor?.takeIf { followEnabled || it == claimed }
    }

    private fun remember(claimed: UUID, walked: Walk, now: Instant) {
        if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
        val ttl = if (walked.survivor == claimed) UNMERGED_TTL_SECONDS else MERGED_TTL_SECONDS
        cache[claimed] = Entry(walked.survivor, now.plusSeconds(ttl), walked.verified)
    }

    /**
     * Walks the `mergedIntoPartyId` chain from [start] to its end.
     *
     * Bounded two ways because a corrupted pointer must not hang a customer request: a hop
     * ceiling, and a visited set so a cycle (A -> B -> A) terminates at the last id that was not
     * already seen rather than looping. Any non-200 read, or a party that is not MERGED, ends the
     * walk at the current id, except a CLOSED one that was merged before.
     */
    private fun walk(start: UUID): Walk {
        var current = start
        val visited = mutableSetOf(start)
        repeat(MAX_HOPS) {
            val hop = survivorOf(current)
            val next = hop.next ?: return Walk(current, hop.known)
            if (!visited.add(next)) {
                Log.warnf("party-merge chain from %s cycles at %s — stopping at %s", start, next, current)
                return Walk(current, verified = false)
            }
            current = next
        }
        Log.warnf("party-merge chain from %s exceeded %d hops — stopping at %s", start, MAX_HOPS, current)
        return Walk(current, verified = false)
    }

    /**
     * One hop: the party [id] was merged into, or no next party if it was not merged or could not be
     * read; [Hop.known] tells those two apart.
     *
     * Requires BOTH a retired status and a non-null `mergedIntoPartyId`. Reading only the
     * pointer would follow a field that party-service leaves populated on a row it no longer
     * considers retired; reading only the status would drop the caller's identity on the floor.
     *
     * A merged duplicate that is closed later keeps its pointer, so CLOSED is followed as MERGED is:
     * the merge is what says that both rows are one person, and closing the duplicate does not undo
     * it. A CLOSED party without a pointer was never merged and ends the walk.
     */
    private fun survivorOf(id: UUID): Hop {
        val response = upstream.get("$partyServiceUrl/api/v1/parties/$id", id.toString())
        if (response.status != Response.Status.OK.statusCode) return UNREADABLE
        val body = response.entity?.toString() ?: return UNREADABLE
        val node = objectMapper.readTree(body)
        val status = node.path("status")
        if (status.asText() !in RETIRED_STATUSES) {
            return Hop(null, known = status.isTextual && status.asText().isNotBlank())
        }
        val pointer = node.path("mergedIntoPartyId").takeIf { !it.isNull && !it.isMissingNode }?.asText()
            ?: return if (status.asText() == MERGED_STATUS) UNREADABLE else Hop(null, known = true)
        return runCatching { UUID.fromString(pointer) }.getOrNull()?.let { Hop(it, known = true) } ?: UNREADABLE
    }

    companion object {
        private const val MERGED_STATUS = "MERGED"
        private val RETIRED_STATUSES = setOf(MERGED_STATUS, "CLOSED")
        private val UNREADABLE = Hop(null, known = false)

        // A merge is irreversible (there is no un-merge endpoint), so the positive answer can be
        // held for a long time; an hour still bounds the blast radius of a bad cache entry.
        private const val MERGED_TTL_SECONDS = 3600L

        // A "not merged" answer must go stale quickly — this is the case that turns into a merge.
        private const val UNMERGED_TTL_SECONDS = 300L

        // Depth of a merge chain (A merged into B, B later merged into C). Real chains are 0-1
        // hops; the ceiling exists so a corrupted pointer cannot spin.
        private const val MAX_HOPS = 5

        private const val MAX_CACHE_ENTRIES = 50_000
    }
}
