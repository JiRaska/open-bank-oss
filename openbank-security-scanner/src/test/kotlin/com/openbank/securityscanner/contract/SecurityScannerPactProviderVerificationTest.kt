// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.contract

import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactFolder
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
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Replays the committed `openbank-admin-ui → openbank-security-scanner` pact against the real
 * application (issue #2327: a committed pact nobody replays cannot catch a wrong request path).
 * The pact's provider states cover the latest scan report, the state where no scan report exists
 * yet, and one page of the ICT incident register.
 *
 * Boot mirrors IctIncidentDurabilityIT: Flyway `migrate-at-start` needs a real Postgres and the
 * `ict-incident-outbox-out` channel runs on the in-memory connector. The scan and incident
 * services are mocked (QuarkusMock swaps the @ApplicationScoped contextual instance, so the
 * constructor-injected resources see the mock through their client proxies) and return the
 * shared [SecurityScannerPactFixtures], which serializes to exactly the JSON the pact asserts.
 *
 * The 401/no-identity shape is NOT part of this pact: `%test` runs with OIDC disabled (the
 * Admin UI never 401s in this lane), so an anonymous interaction could not be replayed here.
 * The negative boundary the pact does pin is the resource's real 404 — "no scan report exists
 * yet" — served by [noReportYet]. Endpoint role gating is pinned by SecurityScannerAuthzTest.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@QuarkusTestResource(SecurityScannerPactProviderVerificationTest.InMemoryKafkaResource::class)
@Provider("openbank-security-scanner")
@PactFolder("../pacts")
@TestSecurity(user = "pact-operator", roles = ["ROLE_OPERATOR"])
class SecurityScannerPactProviderVerificationTest {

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
