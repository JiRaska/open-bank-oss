// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.admission

import com.openbank.domestic.application.port.out.ScreenedName
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.libs.fincrime.ScreeningDecision
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.ScreeningRole
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Every combination of result, transfer scope and completeness flag, for either party. */
class DomesticScreeningScopeTest {

    private class Answer(val status: ScreeningMatchStatus, val score: Double, val complete: ScreeningDecision)

    private val answers = listOf(
        Answer(ScreeningMatchStatus.CLEAR, 0.0, ScreeningDecision.CLEAR),
        Answer(ScreeningMatchStatus.WHITELISTED, 0.9, ScreeningDecision.CLEAR),
        Answer(ScreeningMatchStatus.POTENTIAL_HIT, 0.8, ScreeningDecision.REVIEW),
        Answer(ScreeningMatchStatus.POTENTIAL_HIT, 0.9, ScreeningDecision.BLOCK),
        Answer(ScreeningMatchStatus.HIT, 1.0, ScreeningDecision.BLOCK),
        Answer(ScreeningMatchStatus.ESCALATED, 0.0, ScreeningDecision.BLOCK),
    )

    @Test
    fun `the answers cover every status`() {
        assertThat(answers.map { it.status }).containsAll(ScreeningMatchStatus.entries)
    }

    @Test
    fun `an incomplete match list never passes and never softens a block`() = forEachCase { scope, answer, role ->
        val expected =
            if (answer.complete == ScreeningDecision.BLOCK) ScreeningDecision.BLOCK else ScreeningDecision.REVIEW
        assertThat(decide(scope, answer, role, truncated = true))
            .describedAs("%s %s %s %s", scope, answer.status, answer.score, role)
            .isEqualTo(expected)
    }

    @Test
    fun `without an incomplete list only a potential match between two customers is passed`() =
        forEachCase { scope, answer, role ->
            val passed = scope == DomesticTransferScope.INTERNAL_CLIENT && answer.complete == ScreeningDecision.REVIEW
            val expected = if (passed) ScreeningDecision.CLEAR else answer.complete
            for (truncated in listOf(false, null)) {
                assertThat(decide(scope, answer, role, truncated))
                    .describedAs("%s %s %s %s %s", scope, answer.status, answer.score, role, truncated)
                    .isEqualTo(expected)
            }
        }

    private fun forEachCase(check: (DomesticTransferScope, Answer, ScreeningRole) -> Unit) {
        for (scope in DomesticTransferScope.entries.filter(DomesticScreeningScope::isScreened)) {
            for (answer in answers) ScreeningRole.entries.forEach { check(scope, answer, it) }
        }
    }

    /** [answer] for [role]; the other party is clear on a complete list. */
    private fun decide(scope: DomesticTransferScope, answer: Answer, role: ScreeningRole, truncated: Boolean?) =
        DomesticScreeningScope.decide(
            scope,
            ScreeningRole.entries.map {
                if (it == role) {
                    ScreenedName(ScreeningResult("Name", it, answer.status, answer.score, null), truncated)
                } else {
                    ScreenedName(ScreeningResult("Name", it, ScreeningMatchStatus.CLEAR, 0.0, null), false)
                }
            },
        )
}
