// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.fetchbroker.contract

import au.com.dius.pact.provider.junitsupport.loader.PactFilter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.File

/**
 * Guards the replay coverage of the committed fetch-broker pact (same shape as
 * case-coordinator-agent's CaseCoordinatorPactReplayPartitionTest, #13482). Both folder
 * verification classes select interactions by provider state, so an interaction with NO state,
 * or one selected by neither or both filters, is silently never verified (or verified twice
 * under two identities). This reads the committed pact and the real @PactFilter annotations and
 * requires every interaction to carry a state and to be selected exactly once.
 */
class FetchBrokerPactReplayPartitionTest {

    private val pact: JsonNode = jacksonObjectMapper().readTree(File("../pacts/$PACT_FILE"))

    private val interactions: List<JsonNode> = pact["interactions"].values().toList()

    private fun filterOf(type: Class<*>): String = type.getAnnotation(PactFilter::class.java).value.single()

    private val authenticatedFilter = filterOf(FetchBrokerPactProviderVerificationTest::class.java)
    private val anonymousFilter = filterOf(FetchBrokerAnonymousPactProviderVerificationTest::class.java)

    private fun states(i: JsonNode): List<String> =
        i["providerStates"]?.values()?.map { it["name"].asString() } ?: emptyList()

    // pact-jvm matches a state against the filter with String.matches; an interaction is selected when any state matches.
    private fun selectedBy(i: JsonNode, filter: String) = states(i).any { it.matches(Regex(filter)) }

    @Test
    fun `the committed pact holds the expected interactions`() {
        assertThat(interactions.map { it["description"].asString() }).containsExactlyInAnyOrder(
            "fetch a public regulation page through the broker",
            "the broker refuses a host outside the caller's charter",
            "the broker refuses a request without a credential",
        )
    }

    @Test
    fun `every interaction carries a provider state`() {
        interactions.forEach {
            assertThat(states(it))
                .describedAs("states of %s", it["description"].asString())
                .isNotEmpty()
        }
    }

    @Test
    fun `each interaction is replayed by exactly one folder class`() {
        interactions.forEach { i ->
            val selected = listOf(authenticatedFilter, anonymousFilter).count { selectedBy(i, it) }
            assertThat(selected)
                .describedAs("classes selecting '%s'", i["description"].asString())
                .isEqualTo(1)
        }
    }

    @Test
    fun `the anonymous interaction pins the 401 rejection boundary`() {
        // ADR-0279: a contract that only covers success stays green when the provider stops
        // enforcing authz — the unauthenticated interaction must declare the 401 it is
        // replayed for, not just exist in the pact file.
        val anonymous = interactions.single { selectedBy(it, anonymousFilter) }
        assertThat(anonymous["response"]["status"].asInt())
            .describedAs("anonymous interaction status")
            .isEqualTo(401)
    }

    private companion object {
        const val PACT_FILE = "openbank-regulatory-obligations-watcher-openbank-fetch-broker.json"
    }
}
