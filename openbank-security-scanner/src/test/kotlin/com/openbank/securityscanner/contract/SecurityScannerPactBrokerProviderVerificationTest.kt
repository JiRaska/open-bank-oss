// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.contract

import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactBroker
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.securityscanner.application.IctIncidentService
import com.openbank.securityscanner.application.SecurityScannerService
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Broker-sourced provider verification for openbank-security-scanner — the published-result
 * counterpart to [SecurityScannerPactProviderVerificationTest] (ADR-0250; a @PactFolder class
 * alone publishes nothing, leaving can-i-deploy unanswerable, #7738). Gated on `pactbroker.url`,
 * so it is skipped locally and on the PR lane (the broker has no public ingress, ADR-0056) and
 * runs on main-push. The state handlers and mocks are deliberately duplicated from the folder
 * sibling rather than inherited — a shared parent between two verification classes fails Quarkus
 * test instantiation (the shape every other pair in the fleet uses).
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(SecurityScannerPactBrokerProviderVerificationTest.InMemoryKafkaResource::class)
@Provider("openbank-security-scanner")
@PactBroker(enablePendingPacts = "true")
@EnabledIfSystemProperty(named = "pactbroker.url", matches = ".+")
@TestSecurity(user = "pact-operator", roles = ["ROLE_OPERATOR"])
class SecurityScannerPactBrokerProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port")
    lateinit var port: String

    @BeforeEach
    fun before(context: PactVerificationContext) {
        val scanner = mockk<SecurityScannerService>()
        every { scanner.getLastReport() } returns SecurityScannerPactFixtures.REPORT
        // The 30-minute scheduledScan can fire during a slow verification run; an unstubbed
        // call would log a MockKException from the scheduler thread.
        every { scanner.scanAll(any()) } returns SecurityScannerPactFixtures.REPORT
        QuarkusMock.installMockForType(scanner, SecurityScannerService::class.java)

        val incidents = mockk<IctIncidentService>()
        coEvery {
            incidents.listIncidents(any(), any(), any(), any())
        } returns SecurityScannerPactFixtures.INCIDENTS
        QuarkusMock.installMockForType(incidents, IctIncidentService::class.java)

        context.target = HttpTestTarget("localhost", port.toInt())
    }

    @State("a completed platform scan report is available")
    fun reportAvailable() = Unit

    @State("no scan report exists yet")
    fun noReportYet() {
        // Re-install the mock with an empty store: the resource's 404 branch (ADR-0279 negative
        // case). Runs after @BeforeEach, so the default stubbing above must be overridden here.
        val scanner = mockk<SecurityScannerService>()
        every { scanner.getLastReport() } returns null
        every { scanner.scanAll(any()) } returns SecurityScannerPactFixtures.REPORT
        QuarkusMock.installMockForType(scanner, SecurityScannerService::class.java)
    }

    @State("the ICT incident register holds one open incident")
    fun incidentAvailable() = Unit

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun pactVerificationTestTemplate(context: PactVerificationContext) {
        context.verifyInteraction()
    }

    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("ict-incident-outbox-out") + mapOf(
                "openbank.outbox.dispatch-enabled" to "true",
                "openbank.outbox.poll-interval" to "1s",
                "openbank.outbox.initial-delay" to "1s",
            )

        override fun stop() = InMemoryConnector.clear()
    }
}
