// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.fetchbroker.contract

import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactFilter
import au.com.dius.pact.provider.junitsupport.loader.PactFolder
import com.openbank.fetchbroker.application.WebFetchService
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Replays the committed `openbank-regulatory-obligations-watcher → openbank-fetch-broker` pact
 * against the real MCP endpoint (issue #2327). The two authenticated interactions ride one
 * identity — the watcher agent, token audience pinned to this broker (RFC 8707 / ADR-0383 D1,
 * the same shape FetchBrokerMcpRoutingIT drives). The anonymous 401 interaction is replayed by
 * [FetchBrokerAnonymousPactProviderVerificationTest] under no identity; a single class cannot
 * carry both, and the partition is guarded by FetchBrokerPactReplayPartitionTest.
 *
 * The fetch itself never opens a socket here: WebFetchService is mocked (QuarkusMock swaps the
 * @ApplicationScoped produced bean, so the endpoint sees the mock through its client proxy) and
 * returns the envelopes the real service produces for each state — the allowlist/PDP decision
 * itself is covered by FetchBrokerMcpRoutingIT against the real service.
 */
@QuarkusTest
@Provider("openbank-fetch-broker")
@PactFolder("../pacts")
@TestSecurity(user = FetchBrokerPactFixtures.AGENT_ID)
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = FetchBrokerPactFixtures.AGENT_ID),
        Claim(key = "aud", value = FetchBrokerPactFixtures.AUDIENCE),
    ],
)
@PactFilter("^(?!" + ANONYMOUS_STATE + "\$).*\$")
class FetchBrokerPactProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port")
    lateinit var port: String

    @BeforeEach
    fun before(context: PactVerificationContext) {
        val service = mockk<WebFetchService>()
        coEvery { service.fetch(any(), any(), any()) } coAnswers {
            if (secondArg<String>() == FetchBrokerPactFixtures.OFF_CHARTER_URL) {
                FetchBrokerPactFixtures.DENIED_ENVELOPE
            } else {
                FetchBrokerPactFixtures.FETCHED_ENVELOPE
            }
        }
        QuarkusMock.installMockForType(service, WebFetchService::class.java)
        context.target = HttpTestTarget("localhost", port.toInt())
    }

    @State("the caller may read the requested public page")
    fun readablePage() = Unit

    @State("the requested host is outside the caller's charter")
    fun offCharterHost() = Unit

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun pactVerificationTestTemplate(context: PactVerificationContext) {
        context.verifyInteraction()
    }
}
