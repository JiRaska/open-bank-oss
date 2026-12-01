// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.communication.infrastructure.rest

import com.openbank.communication.domain.GoldenSetEntryNotFoundException
import com.openbank.communication.domain.PersonaNotFoundException
import com.openbank.communication.domain.PlaybookVersionConflictException
import com.openbank.communication.domain.PlaybookVersionNotFoundException
import com.openbank.communication.domain.StyleVersionConflictException
import com.openbank.communication.domain.StyleVersionNotFoundException
import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.api.error.ProblemDetail
import com.openbank.libs.domain.error.DomainException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import java.time.Instant

class CommunicationExceptionMapperEquivalenceTest {
    private data class Case(
        val name: String,
        val exception: DomainException,
        val status: Int,
        val code: String,
        val type: String,
        val title: String,
        val message: String,
    )

    private val cases = listOf(
        Case(
            "persona",
            PersonaNotFoundException("persona 'p' not found"),
            404,
            "COMMUNICATION_PERSONA_NOT_FOUND",
            "urn:openbank:error:communication-persona-not-found",
            "The communication persona does not exist",
            "persona 'p' not found",
        ),
        Case(
            "style missing",
            StyleVersionNotFoundException("style version s missing"),
            404,
            "COMMUNICATION_STYLE_VERSION_NOT_FOUND",
            "urn:openbank:error:communication-style-version-not-found",
            "The style version does not exist",
            "style version s missing",
        ),
        Case(
            "style conflict",
            StyleVersionConflictException("style is stale"),
            409,
            "COMMUNICATION_STYLE_VERSION_CONFLICT",
            "urn:openbank:error:communication-style-version-conflict",
            "The style version conflicts with its current state",
            "style is stale",
        ),
        Case(
            "playbook missing",
            PlaybookVersionNotFoundException("playbook version p missing"),
            404,
            "COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND",
            "urn:openbank:error:communication-playbook-version-not-found",
            "The playbook version does not exist",
            "playbook version p missing",
        ),
        Case(
            "playbook conflict",
            PlaybookVersionConflictException("playbook is stale"),
            409,
            "COMMUNICATION_PLAYBOOK_VERSION_CONFLICT",
            "urn:openbank:error:communication-playbook-version-conflict",
            "The playbook version conflicts with its current state",
            "playbook is stale",
        ),
        Case(
            "golden-set missing",
            GoldenSetEntryNotFoundException("golden-set entry g not found"),
            404,
            "COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND",
            "urn:openbank:error:communication-golden-set-entry-not-found",
            "The golden-set entry does not exist",
            "golden-set entry g not found",
        ),
    )

    @TestFactory
    fun `legacy and typed representations agree`(): List<DynamicTest> = cases.map { case ->
        dynamicTest(case.name) {
            val before = Instant.now()
            val response = DomainExceptionMapper().toResponse(case.exception)
            val after = Instant.now()
            assertThat(response.status).isEqualTo(case.status)
            val problem = response.entity as ProblemDetail
            assertThat(case.exception.message).isEqualTo(case.message)
            assertThat(problem.error).isEqualTo(case.message)
            assertThat(problem.code).isEqualTo(case.code)
            assertThat(problem.type).isEqualTo(case.type)
            assertThat(problem.title).isEqualTo(case.title)
            assertThat(problem.status).isEqualTo(case.status)
            assertThat(problem.detail).isEqualTo(case.message)
            assertThat(problem.message).isEqualTo(case.message)
            assertThat(problem.retryable).isFalse()
            assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
            assertThat(problem.traceId).isEqualTo(problem.correlationId)
            assertThat(problem.timestamp).isBetween(before, after)
        }
    }
}
