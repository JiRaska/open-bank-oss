// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.web

import com.openbank.libs.web.MalformedAcceptHeaderSanitizer.Decision
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Unit coverage of the sanitise DECISION (issue #17597). The end-to-end proof that the mutation is
 * actually seen by content negotiation — i.e. that the 500 is gone on EVERY path, including the
 * routing 404, method-mismatch 405 and secured-401 error responses a `@PreMatching` filter could
 * not reach — lives in a `@QuarkusTest` (openbank-clearing-simulator's
 * `ContentNegotiationRobustnessIT`), which a library module cannot host.
 */
class MalformedAcceptHeaderSanitizerTest {

    @Test
    fun `a wholly-unparseable Accept is dropped so it reads as absent`() {
        for (garbage in listOf(";", "@@@", "/", "application")) {
            assertThat(MalformedAcceptHeaderSanitizer.decide(listOf(garbage)))
                .describedAs("Accept: '%s' must be dropped", garbage)
                .isEqualTo(Decision.Drop)
        }
    }

    @Test
    fun `an Accept carrying no media range at all is dropped`() {
        assertThat(MalformedAcceptHeaderSanitizer.decide(listOf(","))).isEqualTo(Decision.Drop)
        assertThat(MalformedAcceptHeaderSanitizer.decide(listOf(""))).isEqualTo(Decision.Drop)
    }

    @Test
    fun `an all-valid Accept is kept exactly as sent`() {
        assertThat(MalformedAcceptHeaderSanitizer.decide(listOf("application/json"))).isEqualTo(Decision.Keep)
        assertThat(MalformedAcceptHeaderSanitizer.decide(listOf("application/json, text/plain;q=0.5")))
            .isEqualTo(Decision.Keep)
        // A valid but unsatisfiable preference is still "all parseable" — kept, so negotiation can
        // answer its honest 406 rather than being silently widened to a wildcard.
        assertThat(MalformedAcceptHeaderSanitizer.decide(listOf("application/pdf"))).isEqualTo(Decision.Keep)
    }

    @Test
    fun `a mixed Accept keeps only the parseable subset, verbatim`() {
        assertThat(MalformedAcceptHeaderSanitizer.decide(listOf("application/json, ;")))
            .isEqualTo(Decision.Replace("application/json"))
        // q-values and ordering on the surviving ranges are preserved.
        assertThat(MalformedAcceptHeaderSanitizer.decide(listOf("@@@, text/plain;q=0.2, application/json")))
            .isEqualTo(Decision.Replace("text/plain;q=0.2, application/json"))
    }

    @Test
    fun `several Accept header lines are flattened before the decision`() {
        // A client may send more than one Accept line; the ranges from all of them are considered
        // together, so a valid range on any line keeps the request serving.
        assertThat(MalformedAcceptHeaderSanitizer.decide(listOf(";", "application/json")))
            .isEqualTo(Decision.Replace("application/json"))
        assertThat(MalformedAcceptHeaderSanitizer.decide(listOf(";", "@@@"))).isEqualTo(Decision.Drop)
    }
}
