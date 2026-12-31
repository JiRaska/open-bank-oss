// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sanctions.application.usecase

import com.openbank.sanctions.application.port.`in`.ReviewCommand
import com.openbank.sanctions.application.port.`in`.ScreenEntityCommand
import com.openbank.sanctions.application.port.out.SanctionsEntryRepository
import com.openbank.sanctions.application.port.out.SanctionsRepository
import com.openbank.sanctions.domain.model.EntityType
import com.openbank.sanctions.domain.model.NameTokenScore
import com.openbank.sanctions.domain.model.SanctionsCheck
import com.openbank.sanctions.domain.model.SanctionsCheckStatus
import com.openbank.sanctions.domain.model.SanctionsEntry
import com.openbank.sanctions.domain.model.SanctionsEntryMatch
import com.openbank.sanctions.domain.model.SanctionsListType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** A result must be decided over every candidate, or say that it was not. All names are invented. */
class SanctionsCandidateCompletenessTest {
    private val repo = mockk<SanctionsRepository>()
    private val entryRepo = mockk<SanctionsEntryRepository>()
    private val importer = mockk<SanctionsImportService>()
    private val now = Instant.parse("2026-11-12T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val service =
        SanctionsService(repo, entryRepo, importer, clock, ScreeningProfileEvaluator(NoJurisdictions))
    private val subjectId = UUID.randomUUID().toString()
    private val name = "Zorvath Quellinbrook"

    init {
        every { importer.normalizeForSearch(any()) } answers { firstArg<String>().lowercase() }
        coEvery { repo.findByIdempotencyKey(any()) } returns null
        coEvery { repo.saveWithEvent(any(), any()) } answers { firstArg() }
        coEvery { repo.findWhitelistsForSubject(any()) } returns emptyList()
    }

    /** Behaves like the real search: the first `limit` rows of [rows], in order. */
    private fun candidates(rows: List<SanctionsEntryMatch>) {
        coEvery { entryRepo.search(any(), any(), any(), any()) } answers { rows.take(arg(3)) }
    }

    /** Shares the given name only, so the name-structure score drops it at this trigram score. */
    private fun dropped(i: Int) = row("drop-$i", "Zorvath Abernethy", 0.70)

    private fun listed(id: String = "true-1", score: Double = 0.70) = row(id, name, score)

    @Test
    fun `candidates are read up to the limit before the name filter decides`(): Unit = runBlocking {
        candidates(List(10, ::dropped) + listed())

        val result = service.screen(command())

        assertThat(result.status).isEqualTo(SanctionsCheckStatus.POTENTIAL_HIT)
        assertThat(result.matches.map { it.matchedId }).containsExactly("true-1")
        assertThat(result.truncated).isFalse()
    }

    @Test
    fun `exactly the candidate limit is a complete list`(): Unit = runBlocking {
        candidates(List(SanctionsService.CANDIDATE_LIMIT, ::dropped))

        val result = service.screen(command())

        assertThat(result.status).isEqualTo(SanctionsCheckStatus.CLEAR)
        assertThat(result.truncated).isFalse()
    }

    @Test
    fun `one candidate above the limit is never CLEAR`(): Unit = runBlocking {
        candidates(List(SanctionsService.CANDIDATE_LIMIT + 1, ::dropped))

        val result = service.screen(command())

        assertThat(result.status).isEqualTo(SanctionsCheckStatus.POTENTIAL_HIT)
        assertThat(result.truncated).isTrue()
    }

    @Test
    fun `a CUSTOMER screen over a cut list reports no CLEAR PEP outcome`(): Unit = runBlocking {
        candidates(List(SanctionsService.CANDIDATE_LIMIT + 1, ::dropped))

        val result = service.screen(command().copy(profile = "CUSTOMER"))

        assertThat(result.pepStatus).isEqualTo(SanctionsCheckStatus.POTENTIAL_HIT)
    }

    @Test
    fun `a clearance covers a complete list and not the same matches from a cut one`(): Unit = runBlocking {
        val rows = listOf(listed()) + List(SanctionsService.CANDIDATE_LIMIT, ::dropped)
        candidates(rows.dropLast(1))
        val reviewed = whitelist(service.screen(command()))
        coEvery { repo.findWhitelistsForSubject(subjectId) } returns listOf(reviewed)

        assertThat(service.screen(command()).status).isEqualTo(SanctionsCheckStatus.WHITELISTED)

        candidates(rows)
        val cut = service.screen(command())
        assertThat(cut.status).isEqualTo(SanctionsCheckStatus.POTENTIAL_HIT)
        assertThat(cut.truncated).isTrue()
        assertThat(MonitoringScreening(service, clock).uncoveredMatches(command()).matches).isNotEmpty()
        assertThat(MonitoringScreening(service, clock).uncoveredMatches(command()).candidatesCut).isTrue()
    }

    @Test
    fun `a replayed idempotency key answers the stored marker`(): Unit = runBlocking {
        candidates(List(SanctionsService.CANDIDATE_LIMIT + 1, ::dropped))
        val first = service.screen(command())
        coEvery { repo.findByIdempotencyKey(first.idempotencyKey) } returns first

        val replay = service.screen(command().copy(idempotencyKey = first.idempotencyKey))

        assertThat(replay.truncated).isTrue()
    }

    @Test
    fun `a cut check cannot be reviewed to WHITELISTED`(): Unit = runBlocking {
        candidates(listOf(listed()) + List(SanctionsService.CANDIDATE_LIMIT, ::dropped))
        val cut = service.screen(command())
        coEvery { repo.findById(cut.id) } returns cut

        assertThatThrownBy { runBlocking { whitelist(cut) } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("incomplete")
        assertThatThrownBy {
            runBlocking {
                service.review(ReviewCommand(cut.id, "analyst-1", "note", SanctionsCheckStatus.CLEAR))
            }
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("incomplete")
        coVerify(exactly = 0) { repo.updateWithEvent(any(), any()) }
    }

    @Test
    fun `a cut check can still be reviewed to HIT or ESCALATED`(): Unit = runBlocking {
        candidates(listOf(listed()) + List(SanctionsService.CANDIDATE_LIMIT, ::dropped))
        val cut = service.screen(command())
        coEvery { repo.findById(cut.id) } returns cut
        coEvery { repo.updateWithEvent(any(), any()) } answers { firstArg() }

        for (target in listOf(SanctionsCheckStatus.HIT, SanctionsCheckStatus.ESCALATED)) {
            val reviewed = service.review(ReviewCommand(cut.id, "analyst-1", "note", target))

            assertThat(reviewed.status).isEqualTo(target)
            assertThat(reviewed.truncated).isTrue()
        }
    }

    @Test
    fun `more PEP matches than are reported ends CLEAR with the list marked cut`(): Unit = runBlocking {
        candidates(
            List(SanctionsService.REPORTED_MATCH_LIMIT + 1) {
                row("pep-$it", name, 0.95, SanctionsListType.PEP_GLOBAL)
            },
        )

        val result = service.screen(command().copy(profile = "CUSTOMER"))

        assertThat(result.status).isEqualTo(SanctionsCheckStatus.CLEAR)
        assertThat(result.pepStatus).isEqualTo(SanctionsCheckStatus.HIT)
        assertThat(result.truncated).isTrue()
    }

    @Test
    fun `names that normalize alike are searched once`(): Unit = runBlocking {
        candidates(listOf(listed()))

        service.screen(command().copy(aliases = listOf(name.uppercase(), name)))

        coVerify(exactly = 1) { entryRepo.search(any(), any(), any(), any()) }
    }

    @Test
    fun `many names share one candidate budget and using it up is reported`(): Unit = runBlocking {
        candidates(List(SanctionsService.CANDIDATE_LIMIT, ::dropped))
        val withinBudget = SanctionsService.REQUEST_CANDIDATE_BUDGET / SanctionsService.CANDIDATE_LIMIT
        val aliases = List(withinBudget) { "Alias $it" }

        assertThat(service.screen(command().copy(aliases = aliases.drop(1))).truncated).isFalse()
        val over = service.screen(command().copy(aliases = aliases))

        assertThat(over.truncated).isTrue()
        assertThat(over.status).isEqualTo(SanctionsCheckStatus.POTENTIAL_HIT)
    }

    @Test
    fun `an over-limit request is refused and nothing is searched or stored`(): Unit = runBlocking {
        val long = "x".repeat(SanctionsService.MAX_NAME_LENGTH + 1)
        val refused = listOf(
            command().copy(name = long),
            command().copy(aliases = listOf(long)),
            command().copy(aliases = List(SanctionsService.MAX_ALIASES + 1) { "Alias $it" }),
        )

        for (cmd in refused) {
            assertThatThrownBy { runBlocking { service.screen(cmd) } }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        coVerify(exactly = 0) { entryRepo.search(any(), any(), any(), any()) }
        coVerify(exactly = 0) { repo.saveWithEvent(any(), any()) }
    }

    @Test
    fun `a name over the part limit is not filtered and is reported as truncated`(): Unit = runBlocking {
        candidates(listOf(dropped(1)))
        val long = List(NameTokenScore.MAX_QUERY_PARTS + 1) { "o" }.joinToString(" ")

        val result = service.screen(command().copy(name = long))

        assertThat(result.truncated).isTrue()
        assertThat(result.status).isEqualTo(SanctionsCheckStatus.POTENTIAL_HIT)
        assertThat(result.matches.map { it.matchedId }).containsExactly("drop-1")
    }

    @Test
    fun `candidates beyond the scoring budget are kept unfiltered and reported as truncated`(): Unit = runBlocking {
        fun long(first: String, parts: Int) = (listOf(first) + List(parts - 1) { "lo" }).joinToString(" ")
        val perCandidate = NameTokenScore.NAME_WORK + 2 * 60
        val scored = SanctionsService.REQUEST_SCORING_BUDGET / perCandidate
        val command = command().copy(name = long("Zorvath", 60))

        candidates(List(scored, ::dropped))
        val within = service.screen(command)
        candidates(List(scored + 1, ::dropped))
        val over = service.screen(command)

        assertThat(within.status).isEqualTo(SanctionsCheckStatus.CLEAR)
        assertThat(within.truncated).isFalse()
        assertThat(over.status).isEqualTo(SanctionsCheckStatus.POTENTIAL_HIT)
        assertThat(over.truncated).isTrue()
        assertThat(over.matches.map { it.matchedId }).containsExactly("drop-$scored")
    }

    @Test
    fun `a candidate that was not scored still decides HIT`(): Unit = runBlocking {
        val aliases = List(400) { "Zorvath Abernethy" }
        val heavy = List(100) { i -> dropped(i).let { it.copy(entry = it.entry.copy(aliases = aliases)) } }
        candidates(heavy + listed(score = 0.95))

        val result = service.screen(command())

        assertThat(result.truncated).isTrue()
        assertThat(result.status).isEqualTo(SanctionsCheckStatus.HIT)
    }

    @Test
    fun `the refusal of an over-limit request names the limit`(): Unit = runBlocking {
        val long = "x".repeat(SanctionsService.MAX_NAME_LENGTH + 1)
        val expected = mapOf(
            command().copy(name = long) to "name must be at most 500 characters",
            command().copy(aliases = List(SanctionsService.MAX_ALIASES + 1) { "a$it" }) to
                "aliases must hold at most 50 names",
            command().copy(aliases = listOf(long)) to "aliases[0] must be at most 500 characters",
        )

        for ((cmd, message) in expected) {
            assertThatThrownBy { runBlocking { service.screen(cmd) } }.hasMessage(message)
        }
    }

    @Test
    fun `the reported list is bounded, keeps designations over PEP and does not change the status`(): Unit =
        runBlocking {
            val pep = List(SanctionsService.REPORTED_MATCH_LIMIT) {
                row("pep-$it", name, 0.95, SanctionsListType.PEP_GLOBAL)
            }
            candidates(pep + listed(score = 0.70))

            val result = service.screen(command().copy(profile = "CUSTOMER"))

            assertThat(result.matches).hasSize(SanctionsService.REPORTED_MATCH_LIMIT)
            assertThat(result.matches.map { it.matchedId }).contains("true-1")
            assertThat(result.status).isEqualTo(SanctionsCheckStatus.POTENTIAL_HIT)
            assertThat(result.pepStatus).isEqualTo(SanctionsCheckStatus.HIT)
            assertThat(result.truncated).isTrue()
        }

    private fun whitelist(check: SanctionsCheck): SanctionsCheck {
        coEvery { repo.findById(check.id) } returns check
        val stored = slot<SanctionsCheck>()
        coEvery { repo.updateWithEvent(capture(stored), any()) } answers { stored.captured }
        return runBlocking {
            service.review(ReviewCommand(check.id, "analyst-1", "false positive", SanctionsCheckStatus.WHITELISTED))
        }
    }

    private fun command() = ScreenEntityCommand(
        idempotencyKey = UUID.randomUUID().toString(),
        entityType = EntityType.INDIVIDUAL,
        name = name,
        subjectId = subjectId,
    )

    private fun row(
        id: String,
        entryName: String,
        score: Double,
        listType: SanctionsListType = SanctionsListType.OFAC_SDN,
    ) = SanctionsEntryMatch(
        entry = SanctionsEntry(
            listType = listType,
            externalId = id,
            entityType = EntityType.INDIVIDUAL,
            primaryName = entryName,
            searchText = entryName.lowercase(),
            createdAt = now,
            updatedAt = now,
        ),
        matchedName = entryName,
        score = score,
    )
}
