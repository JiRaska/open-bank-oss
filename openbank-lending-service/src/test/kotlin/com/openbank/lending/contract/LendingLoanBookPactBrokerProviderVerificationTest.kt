// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.contract

import au.com.dius.pact.provider.PactVerifyProvider
import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.MessageTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.IgnoreNoPactsToVerify
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactBroker
import com.openbank.lending.integration.MoneyWireShapeIT
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.redis.datasource.RedisDataSource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.ExtendWith

/**
 * The broker half of lending's provider pair (ADR-0314 D4): the same replay as
 * [LendingLoanBookPactProviderVerificationTest], sourced from the Pact Broker and gated on `pactbroker.url`,
 * so it runs on main-push only and PUBLISHES the verification result `can-i-deploy` reads — which
 * the folder class structurally cannot. It is the only permitted second
 * `@Provider("openbank-lending-service")` class; both use [LoanBookPactState].
 */
@QuarkusTest
@TestProfile(MoneyWireShapeIT.IntakeEnabledProfile::class)
@QuarkusTestResource(MoneyWireShapeIT.InMemoryKafkaResource::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
@TestSecurity(user = "service-account-openbank-services", roles = ["ROLE_API"])
@Provider("openbank-lending-service")
@PactBroker
@IgnoreNoPactsToVerify(ignoreIoErrors = "true")
@EnabledIfSystemProperty(named = "pactbroker.url", matches = ".+")
class LendingLoanBookPactBrokerProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        if (context == null) return
        // Mirror of the folder twin: HTTP interactions replay against the running app, asynchronous
        // messages (anacredit's loan.stage_changed) against the package-scoped MessageTestTarget.
        context.target = if (context.interaction.isAsynchronousMessage()) {
            MessageTestTarget(listOf("com.openbank.lending.contract"))
        } else {
            HttpTestTarget("localhost", testPort.toInt())
        }
        context.addStateChangeHandlers(this)
    }

    @Inject
    lateinit var testIdentity: TestIdentityAssociation

    @Inject
    lateinit var redis: RedisDataSource

    /** Same negative-auth handling as the folder twin: no identity for the 401 interaction. */
    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext?) {
        val states = context?.interaction?.providerStates.orEmpty().map { it.name }
        when {
            LoanBookPactState.NO_IDENTITY in states -> testIdentity.setTestIdentity(null)

            DeclineReviewPactState.NAME in states || LoanBookPactState.BORROWER in states ->
                testIdentity.setTestIdentity(DeclineReviewPactState.edgeIdentity())
        }
        context?.verifyInteraction()
    }

    @State(LoanBookPactState.NAME)
    fun oneFixedLoan() = LoanBookPactState.seed()

    @State(LoanBookPactState.ASSESSED)
    fun assessedLoan() = LoanBookPactState.seed(assessed = true)

    @State(LoanBookPactState.BORROWER)
    fun borrowerOwesPartOfTheLoan() = LoanBookPactState.seed()

    @State(DeclineReviewPactState.NAME)
    fun engineDeclinedApplication() = DeclineReviewPactState.seed(redis)

    @State(ExposureQualityPactState.NAME)
    fun assessedForborneLoan() = ExposureQualityPactState.seed()

    @State(AllowanceMovementPactState.NAME)
    fun loanChangedStage() = AllowanceMovementPactState.seed()

    @State(AllowanceMovementPactState.RELEASES)
    fun loansLeftTheBook() = AllowanceMovementPactState.seedReleases()

    @State(LoanBookPactState.NO_IDENTITY)
    fun noIdentity() {
        // Intentionally empty: the state IS the absence of an identity.
    }

    /** Mirror of the folder twin — THIS class is the one whose result reaches the broker. */
    @State(LoanStageChangedPactState.NAME)
    fun loanStageChanged() {
        // No setup: the message is produced deterministically by the @PactVerifyProvider method below.
    }

    @PactVerifyProvider(LoanStageChangedPactState.DESCRIPTION)
    fun produceLoanStageChangedEvent(): String = LoanStageChangedPactState.payload()
}
