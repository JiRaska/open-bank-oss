// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.gdpr

import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class PartyErasureHandlerTest {
    private val mapper = ObjectMapper()
    private val now = Instant.parse("2026-12-24T10:00:00Z")
    private val erasedAt = Instant.parse("2026-12-24T09:59:00Z")
    private val party = UUID.randomUUID()
    private val handler = PartyErasureHandler("openbank-x-service", mapper, Clock.fixed(now, ZoneOffset.UTC))
    private val event = """{"eventType":"PARTY_ERASED","partyId":"$party","erasedAt":"$erasedAt"}"""
    private val items = listOf(
        ErasureItem("grants", ErasureAction.ANONYMISED, 2),
        ErasureItem("loans", ErasureAction.RETAINED, 1, "ADR-0118", LocalDate.parse("2033-12-24")),
        ErasureItem("notes", ErasureAction.RETAINED_PENDING_DECISION, 0, "no period decided"),
    )

    @Test
    fun `the outcome is published after the erase and reads back unchanged`() {
        val steps = mutableListOf<String>()
        runBlocking {
            handler.handle(event, {
                steps += "erase ${it.partyId}"
                items
            }, { steps += it })
        }
        assertThat(steps).hasSize(2)
        assertThat(steps[0]).isEqualTo("erase $party")
        assertThat(ErasureReportJson.read(mapper, steps[1]))
            .isEqualTo(ErasureReport("openbank-x-service", party, erasedAt, now, items))
    }

    @Test
    fun `a failed publish is retried with the erase and then rethrown`() {
        var erased = 0
        assertThatThrownBy {
            runBlocking {
                handler.handle(event, {
                    erased++
                    items
                }, { error("broker down") })
            }
        }.hasMessageContaining("broker down")
        assertThat(erased).isGreaterThan(1)
    }

    @Test
    fun `other events and unreadable payloads are acked without an erase`() {
        listOf("""{"eventType":"PARTY_UPDATED","partyId":"$party"}""", "not json", "{}").forEach { payload ->
            runBlocking { handler.handle(payload, { error("must not erase") }, { error("must not publish") }) }
        }
    }

    @Test
    fun `an erasure event that names no usable party is not acked`() {
        listOf(
            """{"eventType":"PARTY_ERASED","erasedAt":"$erasedAt"}""",
            """{"eventType":"PARTY_ERASED","partyId":"x","erasedAt":"$erasedAt"}""",
            """{"eventType":"PARTY_ERASED","partyId":"$party"}""",
        ).forEach { payload ->
            assertThatThrownBy { runBlocking { handler.handle(payload, { items }, { }) } }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `a report cannot hide a retained dataset or claim completion with nothing in it`() {
        assertThatThrownBy { ErasureItem("loans", ErasureAction.RETAINED, 1) }.hasMessageContaining("basis")
        assertThatThrownBy { ErasureItem("loans", ErasureAction.RETAINED_PENDING_DECISION, 1, " ") }
            .hasMessageContaining("basis")
        assertThatThrownBy { ErasureReport("s", party, erasedAt, now, emptyList()) }
            .hasMessageContaining("without items")
    }
}
