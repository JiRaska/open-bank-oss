// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.rest

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/** ADR-0392: the journal read carries its authenticated origin, and omits it when there is none. */
class JournalEntryResponseOriginTest {

    private val mapper = jacksonObjectMapper()

    private fun response(origin: JournalOriginResponse?) = JournalEntryResponse(
        id = UUID.randomUUID(), entryNumber = 1, transactionId = UUID.randomUUID(), entryDate = "2026-11-30",
        valueDate = "2026-11-30", description = null, status = "POSTED", lines = emptyList(),
        createdAt = "2026-11-30T00:00:00Z", synthetic = false, origin = origin,
    )

    @Test
    fun `origin is serialised with kind and submitter`() {
        val json = mapper.readTree(
            mapper.writeValueAsString(
                response(JournalOriginResponse("BILLING_FEE", "service-account-openbank-billing")),
            ),
        )
        assertThat(json["origin"]["kind"].asText()).isEqualTo("BILLING_FEE")
        assertThat(json["origin"]["submitter"].asText()).isEqualTo("service-account-openbank-billing")
    }

    @Test
    fun `a journal with no origin has no origin key at all, so older bodies are unchanged`() {
        val json = mapper.readTree(mapper.writeValueAsString(response(null)))
        assertThat(json.has("origin")).isFalse()
    }
}
