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
import com.openbank.fetchbroker.application.WebFetchService
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Broker-sourced provider verification for openbank-fetch-broker — the published-result
 * counterpart to the folder classes (ADR-0250; a @PactFolder class alone publishes nothing,
 * leaving can-i-deploy unanswerable, #7738). Gated on `pactbroker.url`: skipped locally and on
 * the PR lane (the broker has no public ingress, ADR-0056), runs on main-push. Serves ALL
 * three states, including the anonymous one: a state the folder twin serves but this twin does
 * not is fatal for can-i-deploy, because the published result then reports success=false for
 * that interaction as a REGRESSION (check-pact-twin-state-parity.py, #9752). The class-level
 * @TestSecurity identity is dropped per-interaction for the anonymous pact the same way
 * consent-service's broker twin does it (TestIdentityAssociation): with no Authorization
 * header on the request, @Authenticated answers the real 401. State handlers and mocks are
 * duplicated from the folder sibling rather than inherited — a shared parent between
 * verification classes fails Quarkus test instantiation.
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
class FetchBrokerPactBrokerProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port")
    lateinit var port: String

    @Inject
    lateinit var testIdentity: TestIdentityAssociation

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

    @State(ANONYMOUS_STATE)
    fun anonymousCredential() = Unit

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun pactVerificationTestTemplate(context: PactVerificationContext) {
        // The anonymous interaction expects 401; class-level @TestSecurity otherwise
        // authenticates every broker replay, including this one, and would answer as if the
        // agent were signed in (consent-service broker-twin pattern).
        if (context.interaction.providerStates.any { it.name == ANONYMOUS_STATE }) {
            testIdentity.setTestIdentity(null)
        }
        context.verifyInteraction()
    }
}
