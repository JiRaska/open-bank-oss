// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.SigningPolicySummary.Lang
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** A co-signer reads the payee verification the initiator confirmed (#15759), in words. */
class SigningPolicySummaryPayeeTest {
    private val mapper = ObjectMapper()

    private fun summary(verification: String?, lang: Lang, amount: String = "120.00") =
        SigningPolicySummary.approvalSummary(
            mapper.readTree(
                """{"kind":"PAYMENT","payload":{"amount":"$amount","currency":"EUR",
                    "creditorIban":"DE89370400440532013000","creditorName":"Erika Mustermann"
                    ${verification?.let { ""","payeeVerification":$it""" }.orEmpty()}}}""",
            ),
            lang,
        )

    @Test
    fun `every outcome has its own sentence in both languages, and only a match says that the name matches`() {
        Lang.entries.forEach { lang ->
            val plain = summary(null, lang)
            val texts = PayeeOutcome.entries.associateWith { summary("""{"outcome":"${it.wire}"}""", lang) }
            assertThat(texts.values).doesNotHaveDuplicates()
            texts.values.forEach { assertThat(it).startsWith(plain).hasSizeGreaterThan(plain.length) }
            // An outcome this version does not know is never presented as a match.
            assertThat(summary("""{"outcome":"something_new"}""", lang)).isEqualTo(texts[PayeeOutcome.UNAVAILABLE])
        }
        assertThat(summary("""{"outcome":"no_match"}""", Lang.EN)).contains("does not match")
        assertThat(summary("""{"outcome":"no_match"}""", Lang.CS)).contains("neodpovídá")
    }

    @Test
    fun `a close match names the holder the initiator was shown`() {
        val verification = """{"outcome":"close_match","matchedName":"Erika Mustermannova"}"""
        assertThat(summary(verification, Lang.EN)).contains("Erika Mustermannova")
        assertThat(summary(verification, Lang.CS)).contains("Erika Mustermannova")
    }

    @Test
    fun `a payment without a verification reads as before`() {
        assertThat(summary(null, Lang.EN))
            .isEqualTo("Payment of EUR 120 to DE89370400440532013000 Erika Mustermann")
    }

    @Test
    fun `an amount out of range is not written out digit by digit`() {
        assertThat(summary(null, Lang.EN, amount = "1E+2000")).hasSizeLessThan(200)
    }
}
