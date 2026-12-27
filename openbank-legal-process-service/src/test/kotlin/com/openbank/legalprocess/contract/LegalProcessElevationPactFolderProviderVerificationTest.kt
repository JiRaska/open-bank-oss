// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.contract

import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactFilter
import au.com.dius.pact.provider.junitsupport.loader.PactFolder
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.elevation.ElevationEnabledProfile
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.extension.ExtendWith
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import javax.sql.DataSource

/**
 * Always-on PR replay of account's and balance's elevation contracts, each with its own machine
 * identity, and the elevation flag on. No interactions is a failure here: the pacts are committed.
 */
@QuarkusTest
@TestProfile(ElevationEnabledProfile::class)
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process_pact")],
)
@TestSecurity(user = "service-account-openbank-balance", roles = ["ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-balance"),
        Claim(key = "preferred_username", value = "service-account-openbank-balance"),
        Claim(key = "client_id", value = "openbank-balance"),
        Claim(key = "sub", value = "service-account-openbank-balance"),
    ],
)
@Provider("openbank-legal-process-service")
@PactFolder("../pacts")
@PactFilter(".*$ELEVATION_STATE.*")
class LegalProcessElevationPactFolderProviderVerificationTest {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var testIdentityAssociation: TestIdentityAssociation

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @BeforeEach
    fun configureTarget(context: PactVerificationContext) {
        context.target = HttpTestTarget("localhost", testPort.toInt())
        context.addStateChangeHandlers(this)
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext) {
        // The same state answers any other service's machine identity with 403, so a pass below is
        // down to the consumer's own identity.
        testIdentityAssociation.setTestIdentity(pactCallerIdentity("openbank-other"))
        assertEquals(403, readAsCurrentIdentity())

        testIdentityAssociation.setTestIdentity(pactCallerIdentity(pactClientOf(context.consumer.name)))
        context.verifyInteraction()
    }

    private fun readAsCurrentIdentity(): Int {
        val uri = URI("http://localhost:$testPort/api/v1/internal/admin-elevations/live?subject=pact-elevated-admin")
        return HttpClient.newHttpClient()
            .send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.discarding())
            .statusCode()
    }

    @State("a live admin elevation for the requested admin")
    fun liveElevation() = ElevationPactState(dataSource).live()

    @State("an expired admin elevation for the requested admin")
    fun expiredElevation() = ElevationPactState(dataSource).expired()

    @State("no admin elevation for the requested admin")
    fun noElevation() = Unit
}
