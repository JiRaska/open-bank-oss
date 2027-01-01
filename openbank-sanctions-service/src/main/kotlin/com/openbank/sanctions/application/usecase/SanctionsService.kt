// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sanctions.application.usecase

import com.openbank.sanctions.application.port.`in`.*
import com.openbank.sanctions.application.port.out.*
import com.openbank.sanctions.domain.model.*
import io.vertx.core.Context
import io.vertx.core.Vertx
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume

@ApplicationScoped
class SanctionsService(
    private val repo: SanctionsRepository,
    private val entryRepo: SanctionsEntryRepository,
    private val importer: SanctionsImportService,
    private val clock: Clock,
    private val profiles: ScreeningProfileEvaluator,
) : SanctionsUseCase {

    /**
     * Map optional listTypes strings from the command to enum values.
     * Null/empty → all known list types; an unrecognised name is a 400, never a silent drop.
     *
     * It used to `mapNotNull`, and that is a compliance defect rather than a tidy-up (#8699).
     * A caller screening against `["OFAC_SDN", "EU_CONSOLIDTED"]` had the misspelled list
     * dropped, kept a non-empty list, and received a screening result — `CLEAR`, typically —
     * computed **without ever consulting the EU list**. Nothing anywhere said so: the response is
     * a normal 201, `checkedLists` records only what was actually checked rather than what was
     * asked for, and no metric or log distinguished a partial screen from a complete one.
     *
     * The all-unrecognised case was the opposite and equally wrong: `takeIf { isNotEmpty() }`
     * fell through to every list, so a caller who asked for one list and mistyped it screened
     * against all seven — the same "an unparseable filter widens" shape as the query filters in
     * this sweep, and a result whose scope no caller chose.
     *
     * ABSENT stays distinguishable from UNPARSEABLE, as #8699 asks by name: a null or empty
     * `listTypes` still means "all enabled lists", and only a value that was supplied and cannot
     * be parsed is rejected. Parsing stays case-SENSITIVE, exactly as before — accepting `ofac_sdn`
     * where only `OFAC_SDN` used to work would widen what the endpoint accepts, which is a
     * separate decision this change deliberately does not make.
     *
     * `IllegalArgumentException` maps to 400 via libs-runtime's shared mapper (#526) — the same
     * route the `aliases[i]` guard in [screen] already relies on.
     */
    private fun resolveTargetLists(cmd: ScreenEntityCommand, profile: ScreeningProfile?): List<SanctionsListType> {
        val requested = cmd.listTypes?.filterNotNull()?.filterNot { it.isBlank() }.orEmpty()
        if (profile != null) {
            // A profile IS a list set. Accepting both would force a silent choice between them,
            // and either choice screens something other than what one of the two inputs asked for.
            require(requested.isEmpty()) { "listTypes cannot be combined with profile" }
            return profile.lists
        }
        if (requested.isEmpty()) return SanctionsListType.entries
        val known = SanctionsListType.entries.joinToString(", ") { it.name }
        return requested.map { raw ->
            runCatching { SanctionsListType.valueOf(raw) }.getOrElse {
                throw IllegalArgumentException("unknown sanctions list type '$raw'; expected one of $known")
            }
        }
    }

    /**
     * Query [SanctionsEntryRepository] using pg_trgm similarity for each name in the command.
     *
     * The name-structure score drops candidates only AFTER the search returned them, so every
     * candidate at or above the floor has to be read. [CANDIDATE_LIMIT] bounds that; one row
     * beyond it is requested to tell a complete list from a cut one.
     */
    private suspend fun performScreening(
        cmd: ScreenEntityCommand,
        targetLists: List<SanctionsListType>,
        searchFloor: Double,
    ): NameScreening {
        val allNames = listOf(cmd.name) + cmd.aliases.filterNotNull()
        val matchMap = mutableMapOf<String, SanctionsEntryMatch>() // key=listType+externalId, keep best

        var candidatesCut = false
        var budget = REQUEST_CANDIDATE_BUDGET
        val work = NameTokenScore.Work(REQUEST_SCORING_BUDGET)
        // Names that normalize alike would run the same search, so they are searched once.
        for ((normalized, name) in allNames.map { importer.normalizeForSearch(it) to it }.distinctBy { it.first }) {
            val query = NameTokenScore.Query(listOf(name), work)
            val limit = minOf(CANDIDATE_LIMIT, budget)
            if (limit == 0) {
                candidatesCut = true
                break
            }
            val results = entryRepo.search(
                normalizedQuery = normalized,
                listTypes = targetLists,
                threshold = searchFloor,
                limit = limit + 1,
            )
            val read = results.take(limit)
            if (results.size > limit || query.overPartLimit) candidatesCut = true
            budget -= read.size
            // The trigram search finds candidates; the name-structure score decides how close they
            // are, so a shared given name alone cannot make a match (NameTokenScore). CPU only, and
            // proportional to the candidates read, so it runs off the event loop.
            onWorker {
                for (found in read) {
                    ensureActive()
                    val score = query.decide(
                        trigramScore = found.score,
                        entryNames = found.entry.names(),
                        searchFloor = searchFloor,
                        reviewFloor = ScreeningProfileEvaluator.POTENTIAL_HIT_THRESHOLD,
                        hitFloor = ScreeningProfileEvaluator.HIT_THRESHOLD,
                    ) ?: continue
                    val m = found.copy(score = score)
                    val key = "${m.entry.listType}:${m.entry.externalId ?: m.entry.primaryName}"
                    val existing = matchMap[key]
                    if (existing == null || m.score > existing.score) matchMap[key] = m
                }
            }
            if (work.exceeded) candidatesCut = true
        }

        val hits = matchMap.values.sortedByDescending { it.score }.map { m ->
            nameMatch(m.entry.listType, m.entry.externalId, m.entry.primaryName, m.entry.programs, m.score)
        }
        return NameScreening(profiles.statusOf(hits), hits, candidatesCut)
    }

    private class NameScreening(
        val status: SanctionsCheckStatus,
        val matches: List<SanctionsMatch>,
        val candidatesCut: Boolean,
    )

    /** The inputs of a screen after parsing: the profile, the country data and the lists it reads. */
    internal class ScreenedInputs(
        val profile: ScreeningProfile?,
        val country: String?,
        val bankIdentifier: String?,
        val targetLists: List<SanctionsListType>,
    )

    /** The result of [evaluate]. */
    internal class Evaluation(
        val inputs: ScreenedInputs,
        val outcome: ScreeningProfileEvaluator.Outcome,
        val jurisdiction: List<SanctionsMatch>,
        val clearable: List<SanctionsMatch>,
        val nameClearance: SanctionsCheck?,
        val checkedAt: Instant,
        /** The candidate search was cut: entries exist that nothing here has looked at. */
        val candidatesCut: Boolean,
    )

    /**
     * Everything [screen] decides before it stores a check: the matches, how they split into
     * jurisdiction and clearable name matches, and the clearance covering the latter, if any.
     * Ongoing monitoring (ADR-0376) evaluates a subject through this same function, so the two
     * cannot drift apart on thresholds, lists or what a clearance covers.
     */
    internal suspend fun evaluate(cmd: ScreenEntityCommand): Evaluation {
        val profile = profiles.parseProfile(cmd.profile)
        val country = profiles.parseCountry(cmd.country)
        val bankIdentifier = profiles.parseBankIdentifier(cmd.bankIdentifier)
        val targetLists = resolveTargetLists(cmd, profile)
        val names = performScreening(cmd, targetLists, profiles.nameSearchFloor(profile))
        val combined = profiles.combine(
            profile,
            names.status,
            names.matches,
            profiles.screenJurisdictions(country, bankIdentifier, targetLists),
        )
        // A cut search establishes nothing about the entries it did not return: never CLEAR.
        val outcome = if (names.candidatesCut) combined.needingReview() else combined
        val checkedAt = Instant.now(clock)
        // A clearance dismisses a NAME false positive ("this subject is not the listed person").
        // A jurisdiction match is a fact about the country, with no identity to be mistaken
        // about, so no clearance ever covers it: the name matches may be cleared, and the status
        // is then whatever the jurisdiction matches alone make it — never WHITELISTED.
        val (jurisdiction, clearable) = outcome.matches.filterNot { it.matchKind == MatchKind.PEP }
            .partition { it.matchKind == MatchKind.JURISDICTION }
        // No clearance covers a cut list: it was granted on identities, and some are unknown here.
        val nothingToClear = outcome.status == SanctionsCheckStatus.CLEAR || clearable.isEmpty()
        val nameClearance = if (nothingToClear || names.candidatesCut) {
            null
        } else {
            findCoveringClearance(cmd, clearable, checkedAt)
        }
        return Evaluation(
            ScreenedInputs(profile, country, bankIdentifier, targetLists),
            outcome,
            jurisdiction,
            clearable,
            nameClearance,
            checkedAt,
            names.candidatesCut,
        )
    }

    override suspend fun screen(cmd: ScreenEntityCommand): SanctionsCheck {
        // #7867: reject a null JSON array element with a 400 (IllegalArgumentException) before
        // any dereference turns it into an NPE-driven 500. Jackson does not null-check
        // collection elements, so `[null]` reaches here despite the Kotlin element type.
        cmd.aliases.forEachIndexed { index, alias ->
            requireNotNull(alias) { "aliases[$index] must not be null" }
        }
        // Same defect class one field over, found by fleet fuzzing (run 34017868446):
        // `{"listTypes": [null]}` NPE'd inside resolveTargetLists' isBlank and answered 500.
        cmd.listTypes?.forEachIndexed { index, listType ->
            requireNotNull(listType) { "listTypes[$index] must not be null" }
        }
        repo.findByIdempotencyKey(cmd.idempotencyKey)?.let { return it }
        requireWithinBounds(cmd)
        val evaluation = evaluate(cmd)
        val profile = evaluation.inputs.profile
        val country = evaluation.inputs.country
        val bankIdentifier = evaluation.inputs.bankIdentifier
        val targetLists = evaluation.inputs.targetLists
        val outcome = evaluation.outcome
        val status = outcome.status
        val matches = outcome.matches.reportable()
        val checkedAt = evaluation.checkedAt
        val jurisdiction = evaluation.jurisdiction
        val nameClearance = evaluation.nameClearance
        val clearance = nameClearance.takeIf { jurisdiction.isEmpty() }
        val namesCleared = nameClearance != null && clearance == null
        val check = SanctionsCheck(
            id = UUID.randomUUID(), idempotencyKey = cmd.idempotencyKey,
            entityType = cmd.entityType, name = cmd.name, aliases = cmd.aliases.filterNotNull(),
            dateOfBirth = cmd.dateOfBirth, nationality = cmd.nationality,
            identifiers = cmd.identifiers,
            status = when {
                clearance != null -> SanctionsCheckStatus.WHITELISTED
                namesCleared -> profiles.statusOf(jurisdiction)
                else -> status
            },
            matches = matches,
            overallScore = if (namesCleared) jurisdiction.maxOf { it.matchScore } else outcome.overallScore,
            checkedLists = targetLists,
            reviewedBy = clearance?.reviewedBy,
            reviewNote = clearance?.reviewNote,
            checkedAt = checkedAt,
            reviewedAt = clearance?.reviewedAt,
            subjectId = cmd.subjectId,
            clearanceExpiresAt = clearance?.clearanceExpiresAt,
            profile = profile,
            country = country,
            bankIdentifier = bankIdentifier,
            pepStatus = outcome.pepStatus,
            truncated = evaluation.candidatesCut || matches.size < outcome.matches.size,
        )
        return repo.saveWithEvent(check, EVENT_SCREENED)
    }

    /**
     * A review never skips a fresh screen. It covers only the same explicit subject and the exact
     * list-entry identities the analyst reviewed; a new entry, changed subject or expired decision
     * therefore keeps the fresh blocking result (#11694).
     */
    internal suspend fun findCoveringClearance(
        cmd: ScreenEntityCommand,
        currentMatches: List<SanctionsMatch>,
        now: Instant,
    ): SanctionsCheck? {
        val subjectId = cmd.subjectId?.takeIf { it.isNotBlank() } ?: return null
        val currentIdentities = currentMatches.map(::matchIdentity).toSet()
        return repo.findWhitelistsForSubject(subjectId)
            .filter { clearance ->
                clearance.clearanceExpiresAt?.isAfter(now) == true &&
                    clearance.sameSubject(cmd) &&
                    clearance.matches.map(::matchIdentity).containsAll(currentIdentities)
            }
            .maxByOrNull { it.reviewedAt ?: it.checkedAt }
    }

    companion object {
        /**
         * Emitted by [screen]: an automated screening produced a status from list matching.
         *
         * Unchanged on purpose — audit-service already archives this topic, and renaming the
         * existing type would be a breaking change for no gain. The differentiation is achieved
         * by giving the OTHER path its own type, below.
         */
        const val EVENT_SCREENED = "SanctionChecked"

        /**
         * Emitted by [review]: a human analyst manually dispositioned an existing check.
         *
         * These two events are not the same business fact, and a consumer must be able to tell
         * them apart from the envelope alone. Until #1035 they shared `"SanctionChecked"`, so the
         * topic carried two meanings under one name and any consumer switching on `eventType` —
         * which is how every consumer in this fleet dispatches, `PartyEventConsumer` included —
         * could not route them differently.
         *
         * Discriminating on the payload instead is not a substitute: it would mean inferring the
         * path from `reviewedAt != null`, i.e. deriving an event's identity from a nullable
         * aggregate field that stays set forever after the first review. That is the sentinel
         * trap this repo has already paid for elsewhere; the envelope has to carry the fact.
         *
         * Differentiating BEFORE any consumer exists is the whole point: aml-service has no
         * consumer for this topic today (`@Incoming` count in `openbank-aml-service/src/main` is
         * 1, and it is the party-events one), so this change breaks nothing. Once a consumer
         * exists it cannot be retrofitted without a coordinated rollout.
         */
        const val EVENT_REVIEWED = "SanctionReviewed"
        private const val CLEARANCE_DAYS = 90L
        private const val INCOMPLETE_NOT_RELEASABLE =
            "CLEAR and WHITELISTED are not available for a check whose match list is incomplete"

        /** The same input bounds as a monitoring registration; over them a screen is refused. */
        const val MAX_NAME_LENGTH = 500
        const val MAX_ALIASES = 50

        /** Candidates read per request over all names; used up means the result is truncated. */
        const val REQUEST_CANDIDATE_BUDGET = 15_000

        /**
         * Scoring work per request, see [NameTokenScore.Work]. Candidates beyond it keep their
         * trigram score, and the result is truncated.
         */
        const val REQUEST_SCORING_BUDGET = 1_000_000

        /** Candidates read per screened name; a result at this bound is marked truncated. */
        const val CANDIDATE_LIMIT = 10_000

        /**
         * Matches stored and returned per check, which also bounds the outbox event size. The
         * status is decided over every match; only the reported list is bounded.
         */
        const val REPORTED_MATCH_LIMIT = 1_000
    }

    override suspend fun review(cmd: ReviewCommand): SanctionsCheck {
        val check = repo.findById(cmd.checkId) ?: error("Sanctions check not found: ${cmd.checkId}")
        if (cmd.newStatus == SanctionsCheckStatus.WHITELISTED) {
            require(!check.subjectId.isNullOrBlank()) {
                "WHITELISTED requires an explicit subject identity on the screened check"
            }
            require(check.matches.isNotEmpty()) {
                "WHITELISTED requires at least one reviewed match identity"
            }
            require(check.truncated != true) {
                INCOMPLETE_NOT_RELEASABLE
            }
        }
        // CLEAR releases as much as WHITELISTED does, and one person can set it: same refusal.
        if (cmd.newStatus == SanctionsCheckStatus.CLEAR) {
            require(check.truncated != true) { INCOMPLETE_NOT_RELEASABLE }
        }
        val reviewedAt = Instant.now(clock)
        val updated = check.copy(
            status = cmd.newStatus,
            reviewedBy = cmd.reviewedBy,
            reviewNote = cmd.note,
            reviewedAt = reviewedAt,
            clearanceExpiresAt = if (cmd.newStatus == SanctionsCheckStatus.WHITELISTED) {
                reviewedAt.plus(java.time.Duration.ofDays(CLEARANCE_DAYS))
            } else {
                null
            },
        )
        // updateWithEvent, not saveWithEvent: this check already exists, and the aggregate's id is
        // application-assigned, so the insert path would schedule an INSERT and collide with its
        // own primary key (ADR-0126 D3).
        return repo.updateWithEvent(updated, EVENT_REVIEWED)
    }

    override suspend fun getById(id: UUID) = repo.findById(id)
    override suspend fun listHits() = repo.findByStatus(SanctionsCheckStatus.HIT)
    override suspend fun listPending() = repo.findByStatus(SanctionsCheckStatus.POTENTIAL_HIT)
    override suspend fun listChecks() = repo.listChecks()
}

/** Runs CPU work on a worker thread and returns to the caller's Vert.x context, where it has one. */
internal suspend fun <T> onWorker(block: suspend CoroutineScope.() -> T): T {
    val caller = Vertx.currentContext()
    return try {
        withContext(Dispatchers.Default, block)
    } finally {
        if (caller != null && Vertx.currentContext() != caller) resumeOn(caller)
    }
}

/**
 * Continues on [context]. Always suspends: the continuation runs only from the context's own
 * callback, however soon that comes, so nothing after this call runs on the calling thread.
 */
internal suspend fun resumeOn(context: Context): Unit = suspendCoroutineUninterceptedOrReturn { continuation ->
    context.runOnContext { continuation.intercepted().resume(Unit) }
    COROUTINE_SUSPENDED
}

private fun requireWithinBounds(cmd: ScreenEntityCommand) {
    require(cmd.name.length <= SanctionsService.MAX_NAME_LENGTH) {
        "name must be at most ${SanctionsService.MAX_NAME_LENGTH} characters"
    }
    require(cmd.aliases.size <= SanctionsService.MAX_ALIASES) {
        "aliases must hold at most ${SanctionsService.MAX_ALIASES} names"
    }
    cmd.aliases.forEachIndexed { index, alias ->
        require((alias?.length ?: 0) <= SanctionsService.MAX_NAME_LENGTH) {
            "aliases[$index] must be at most ${SanctionsService.MAX_NAME_LENGTH} characters"
        }
    }
}

/** Never CLEAR: the outcome of a screen whose candidate search was cut. */
private fun ScreeningProfileEvaluator.Outcome.needingReview() = ScreeningProfileEvaluator.Outcome(
    status = status.atLeastPotentialHit(),
    pepStatus = pepStatus?.atLeastPotentialHit(),
    matches = matches,
    overallScore = overallScore,
)

private fun SanctionsCheckStatus.atLeastPotentialHit() =
    if (this == SanctionsCheckStatus.CLEAR) SanctionsCheckStatus.POTENTIAL_HIT else this

/**
 * At most [SanctionsService.REPORTED_MATCH_LIMIT] matches, in their original order. PEP matches
 * are dropped first: they neither decide the status nor are ever covered by a clearance.
 * So a CUSTOMER check whose only matches are PEP can be CLEAR with `truncated = true`: the status
 * and `pepStatus` were decided over all of them, only the reported list is shorter.
 */
private fun List<SanctionsMatch>.reportable(): List<SanctionsMatch> {
    if (size <= SanctionsService.REPORTED_MATCH_LIMIT) return this
    val (pep, deciding) = partition { it.matchKind == MatchKind.PEP }
    val kept = (deciding + pep).take(SanctionsService.REPORTED_MATCH_LIMIT).toHashSet()
    return filter { it in kept }
}

internal fun matchIdentity(match: SanctionsMatch): Pair<SanctionsListType, String> =
    match.listType to (match.matchedId?.let { "id:$it" } ?: "name:${match.matchedName}")

/** One list entry as a name match; the legacy path reports it without a kind. */
internal fun nameMatch(
    listType: SanctionsListType,
    externalId: String?,
    primaryName: String,
    programs: List<String>,
    score: Double,
) = SanctionsMatch(
    listType = listType,
    matchType = when {
        score >= 0.95 -> MatchType.EXACT
        score >= 0.80 -> MatchType.FUZZY
        else -> MatchType.PHONETIC
    },
    matchScore = score,
    matchedName = primaryName,
    matchedId = externalId,
    listEntryDate = null,
    programs = programs,
)

/** Every name a list entry is known by: the primary name and its aliases. */
internal fun SanctionsEntry.names(): List<String> = listOf(primaryName) + aliases

private fun SanctionsCheck.sameSubject(cmd: ScreenEntityCommand): Boolean = subjectId == cmd.subjectId &&
    entityType == cmd.entityType &&
    name == cmd.name &&
    aliases == cmd.aliases.filterNotNull() &&
    dateOfBirth == cmd.dateOfBirth &&
    nationality == cmd.nationality &&
    identifiers == cmd.identifiers &&
    profile?.name == cmd.profile?.takeIf { it.isNotBlank() } &&
    country == cmd.country?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } &&
    bankIdentifier == cmd.bankIdentifier?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
