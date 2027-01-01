// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.adapter

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.lending.infrastructure.client.JournalResponse
import com.openbank.lending.infrastructure.client.LedgerCallGuard
import com.openbank.lending.infrastructure.client.LendingLedgerConfig
import com.openbank.lending.infrastructure.client.PostJournalRequest
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import org.jboss.resteasy.reactive.RestResponse
import java.time.Clock
import java.util.UUID

/** Answers of a ledger that has booked the journal, most of them with lines that lending cannot read. */
internal object LedgerAnswers {
    val unreadable = mapOf(
        "not a number" to """[{"side":"DEBIT","amount":"abc","currencyCode":"EUR"}]""",
        "needs rounding" to """[{"side":"DEBIT","amount":1.005,"currencyCode":"EUR"}]""",
        "unknown currency" to """[{"side":"DEBIT","amount":1.00,"currencyCode":"?"}]""",
        "mixed currencies" to """[{"side":"DEBIT","amount":1.00,"currencyCode":"EUR"},""" +
            """{"side":"DEBIT","amount":1.00,"currencyCode":"CZK"}]""",
        "no side" to """[{"amount":1.00,"currencyCode":"EUR"}]""",
        "no amount" to """[{"side":"DEBIT","currencyCode":"EUR"}]""",
        "no currency" to """[{"side":"DEBIT","amount":1.00}]""",
        "null line" to "[null]",
    )

    /** As the ledger writes them: a number with the scale of its column. */
    const val READABLE = """[{"side":"DEBIT","amount":11900.000000,"currencyCode":"EUR"},""" +
        """{"side":"CREDIT","amount":11900.000000,"currencyCode":"EUR"}]"""

    /** The real adapter; every posting is answered as a replay with [lines], read as the REST client reads it. */
    fun adapter(lines: String, clock: Clock, mapper: ObjectMapper = jacksonObjectMapper()): RestLedgerPostingAdapter {
        val guard = mockk<LedgerCallGuard>()
        val config = mockk<LendingLedgerConfig> { every { systemActorId() } returns UUID(0, 1) }
        fun answer(request: PostJournalRequest): JournalResponse = mapper.readValue(
            """{"id":"${UUID.randomUUID()}","transactionId":"${request.transactionId}","status":"POSTED",""" +
                """"entryDate":"${request.entryDate}","lines":$lines}""",
        )
        every { guard.postJournal(any()) } answers { Uni.createFrom().item(answer(firstArg())) }
        every { guard.postJournalWithHeaders(any()) } answers {
            Uni.createFrom().item(
                RestResponse.ResponseBuilder.create(RestResponse.Status.CREATED, answer(firstArg()))
                    .header("Idempotent-Replayed", "true").build(),
            )
        }
        return RestLedgerPostingAdapter(guard, config, clock).also { it.objectMapper = mapper }
    }
}
