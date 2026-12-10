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
import au.com.dius.pact.provider.junitsupport.loader.PactBroker
import au.com.dius.pact.provider.junitsupport.loader.PactFilter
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
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Broker-sourced provider verification for openbank-fetch-broker — the published-result
 * counterpart to the folder classes (ADR-0250; a @PactFolder class alone publishes nothing,
 * leaving can-i-deploy unanswerable, #7738). Gated on `pactbroker.url`: skipped locally and on
 * the PR lane (the broker has no public ingress, ADR-0056), runs on main-push. Covers the two
 * authenticated states; the anonymous 401 state is a PR-lane-only concern and stays folder-sourced
 * in [FetchBrokerAnonymousPactProviderVerificationTest]. State handlers and mocks are duplicated from the folder sibling rather than inherited — a
 * shared parent between verification classes fails Quarkus test instantiation.
 */
@QuarkusTest
@Provider("openbank-fetch-broker")
@PactBroker(enablePendingPacts = "true")
@EnabledIfSystemProperty(named = "pactbroker.url", matches = ".+")
@TestSecurity(user = FetchBrokerPactFixtures.AGENT_ID)
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = FetchBrokerPactFixtures.AGENT_ID),
        Claim(key = "aud", value = FetchBrokerPactFixtures.AUDIENCE),
    ],
)
@PactFilter("^(?!" + ANONYMOUS_STATE + "\$).*\$")
class FetchBrokerPactBrokerProviderVerificationTest {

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
