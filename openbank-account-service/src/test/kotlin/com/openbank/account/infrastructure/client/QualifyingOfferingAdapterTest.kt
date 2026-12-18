// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.client

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.BooleanNode
import com.fasterxml.jackson.databind.node.IntNode
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.TextNode
import com.openbank.account.application.port.out.QualifyingOfferings
import io.mockk.coEvery
import io.mockk.mockk
import jakarta.ws.rs.ProcessingException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * ADR-0405 D6: the adapter re-checks every qualifying entry and never shortens the list, so a
 * malformed or off-market entry makes the whole answer Unavailable rather than turning two
 * candidates into one.
 */
class QualifyingOfferingAdapterTest {

    private val reads = mockk<ResilientProductCatalogReads>()
    private val adapter = QualifyingOfferingAdapter(reads)
    private val at = Instant.parse("2026-12-13T10:00:00Z")
    private val capability = "legal.protected-account"

    private fun entry(
        state: String = "PUBLISHED",
        countries: Set<String> = setOf("CZ"),
        declared: String? = capability,
        currency: String? = "CZK",
        overdraft: JsonNode? = BooleanNode.FALSE,
    ): CatalogQualifyingOfferingResponse {
        val offeringId = UUID.randomUUID().toString()
        return CatalogQualifyingOfferingResponse(
            offeringId = offeringId,
            offeringCode = "CZ_PROTECTED_ACCOUNT",
            revision = CatalogRevisionResponse(
                id = UUID.randomUUID().toString(),
                offeringId = offeringId,
                number = 2,
                state = state,
                contentHash = "a".repeat(64),
                content = CatalogRevisionContent(
                    attributes = CatalogRevisionAttributes(currency, declared, CatalogFeatures(overdraft)),
                ),
                marketCountries = countries,
            ),
        )
    }

    private fun answering(vararg entries: CatalogQualifyingOfferingResponse) {
        coEvery { reads.qualifyingOfferings(capability, "CZ", at) } returns CatalogRead.Answered(entries.toList())
    }

    @Test
    fun `a valid entry carries the revision's currency and pin`(): Unit = runBlocking {
        val only = entry()
        answering(only)

        val answer = adapter.qualifying(capability, "CZ", at) as QualifyingOfferings.Answered

        assertThat(answer.offerings).singleElement().satisfies({
            assertThat(it.currency).isEqualTo("CZK")
            assertThat(it.revision.revisionId.toString()).isEqualTo(only.revision.id)
            assertThat(it.revision.number).isEqualTo(2)
        })
    }

    @Test
    fun `two valid entries stay two`(): Unit = runBlocking {
        answering(entry(), entry())

        assertThat((adapter.qualifying(capability, "CZ", at) as QualifyingOfferings.Answered).offerings).hasSize(2)
    }

    @Test
    fun `any malformed entry makes the whole answer unavailable, never a shorter list`(): Unit = runBlocking {
        for (bad in listOf(
            entry(state = "DRAFT"),
            entry(countries = setOf("SK")),
            entry(declared = "legal.other"),
            entry(currency = null),
            entry(currency = "czk"),
            entry(currency = "ZZZ"),
        )) {
            answering(entry(), bad)
            assertThat(adapter.qualifying(capability, "CZ", at)).isEqualTo(QualifyingOfferings.Unavailable)
        }
    }

    @Test
    fun `an offering is refused unless it says overdraft is exactly false`(): Unit = runBlocking {
        for (overdraft in listOf(BooleanNode.TRUE, null, NullNode.instance, TextNode("false"), IntNode(0))) {
            answering(entry(overdraft = overdraft))
            assertThat(adapter.qualifying(capability, "CZ", at))
                .describedAs("overdraft=%s", overdraft)
                .isEqualTo(QualifyingOfferings.Unavailable)
        }
    }

    @Test
    fun `transport faults, refusals and a missing route are unavailable`(): Unit = runBlocking {
        coEvery { reads.qualifyingOfferings(capability, "CZ", at) } throws ProcessingException("refused")
        assertThat(adapter.qualifying(capability, "CZ", at)).isEqualTo(QualifyingOfferings.Unavailable)
        coEvery { reads.qualifyingOfferings(capability, "CZ", at) } returns CatalogRead.Refused(403)
        assertThat(adapter.qualifying(capability, "CZ", at)).isEqualTo(QualifyingOfferings.Unavailable)
        coEvery { reads.qualifyingOfferings(capability, "CZ", at) } returns CatalogRead.NotFound
        assertThat(adapter.qualifying(capability, "CZ", at)).isEqualTo(QualifyingOfferings.Unavailable)
    }
}
