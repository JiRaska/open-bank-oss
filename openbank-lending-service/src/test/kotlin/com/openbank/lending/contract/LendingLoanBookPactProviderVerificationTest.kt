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
import au.com.dius.pact.provider.junitsupport.loader.PactFolder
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
import org.eclipse.microprofile.config.ConfigProvider
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.extension.ExtendWith
import java.sql.DriverManager

/**
 * Provider replay of the risk engine's loan-book pact (ADR-0314 D4) — lending's FIRST provider
 * contract. Reads `pacts/` (`@PactFolder`, git-pact, ADR-0063) and replays every interaction whose
 * provider is `openbank-lending-service` against the running Quarkus test instance and a real
 * Postgres. Always runs on a PR: no broker, no gate. This is the half that can catch a wrong PATH —
 * the consumer's mock answers any path it is asked for (CLAUDE.md, Contract tests).
 *
 * Customer-edge's decline-review pact is replayed here too, as the edge's own service account
 * ([DeclineReviewPactState]), because the customer route refuses every other caller.
 *
 * Authentication: the loan-book endpoint admits ROLE_API (the risk engine's M2M token), so Pact replays as
 * that role; OPA is not enforced in tests, the rego rule is held by `lending_rest_ext_test.rego`.
 *
 * This is the git-pact half of the sanctioned pair; [LendingLoanBookPactBrokerProviderVerificationTest] is the
 * broker half (main-push only), which publishes the verification `can-i-deploy` reads. Both use
 * [LoanBookPactState], so an added `@State` cannot land in one and not the other.
 *
 * ## Both interaction kinds, one class (party-service precedent)
 *
 * Since anacredit-service's `loan.stage_changed` message pact landed, this provider holds HTTP
 * interactions (risk-engine loan-book) AND an asynchronous message interaction. They are verified by
 * THIS one class, not split: two `@Provider("openbank-lending-service")` classes each load every pact
 * for the provider from their source, so a message-only sibling would still try to replay the HTTP
 * interactions (and this class would fail the message one with no producer). Instead the target is
 * chosen per interaction in [configureTarget] — `HttpTestTarget` for requests, package-scoped
 * `MessageTestTarget` for asynchronous messages (the classpath-wide ClassGraph scan throws on the JDK
 * 25 toolchain). The message producer is [LoanStageChangedPactState], shared with the broker twin.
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
@PactFolder("../pacts")
@IgnoreNoPactsToVerify(ignoreIoErrors = "true")
class LendingLoanBookPactProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        if (context == null) return
        // Package-scoped scan: the default classpath-wide ClassGraph scan throws on the JDK 25 toolchain.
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

    /**
     * The class-level `@TestSecurity` authenticates every request, which would turn the consumer's
     * 401 interaction green-by-accident into a 200 mismatch — or, worse, hide a provider that stopped
     * enforcing authz. For the negative state the test identity is cleared, so the request arrives
     * anonymous, exactly as the consumer encoded it.
     */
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
        // Intentionally empty: the state IS the absence of an identity (see verifyPacts).
    }

    @State(LoanStageChangedPactState.NAME)
    fun loanStageChanged() {
        // No setup: the message is produced deterministically by the @PactVerifyProvider method below.
    }

    @PactVerifyProvider(LoanStageChangedPactState.DESCRIPTION)
    fun produceLoanStageChangedEvent(): String = LoanStageChangedPactState.payload()
}

/**
 * The provider state both loan-book verification classes share ([LendingLoanBookPactProviderVerificationTest]
 * and [LendingLoanBookPactBrokerProviderVerificationTest]) — one seed, so the broker replay cannot drift from
 * the folder replay.
 *
 * Plain JDBC: the reactive repositories cannot be driven from a JUnit callback without a Vert.x
 * context (HR000068). The loan is disbursed in 2020, the pact's as-of year, so it is the whole
 * book at that date regardless of what other tests in the JVM booked today. The application is
 * DISBURSED, a canonical origination state: the Testcontainer is shared by every test class in
 * the JVM, and the column's legacy default, PROPOSED, is a value the domain enum cannot read,
 * which 500s any test that lists applications. Idempotent: a re-run
 * against a warm container finds the rows and changes nothing.
 */
object LoanBookPactState {
    const val NAME = "the loan book holds one active FIXED CZK loan with two remaining installments"

    /** The same loan, read by the customer edge for its owner; replayed as the edge's service account. */
    const val BORROWER = "the pact borrower still owes 2009.95 CZK of a 3000.00 CZK loan"

    /** The same loan with a stage recorded for the as-of day itself. */
    const val ASSESSED = "the loan book holds one active CZK loan assessed in stage 3 on 2020-06-30"

    /** The negative-auth state: the request carries no identity and must be refused 401. */
    const val NO_IDENTITY = "no valid identity is presented"

    private const val APP = "0190a4c0-0000-7000-8000-0000000a0001"
    private const val LOAN = "0190a4c0-0000-7000-8000-0000000b0001"
    private const val PARTY = "0190a4c0-0000-7000-8000-0000000c0001"

    /** [assessed] false removes the assessment, so the states do not depend on the order they run in. */
    fun seed(assessed: Boolean = false) {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { c ->
            c.createStatement().use { s ->
                statements().forEach(s::addBatch)
                s.addBatch("DELETE FROM loan_provisioning WHERE loan_id = '$LOAN'")
                if (assessed) s.addBatch(ASSESSMENT)
                s.executeBatch()
            }
        }
    }

    private const val ASSESSMENT = "INSERT INTO loan_provisioning (loan_id, period, as_of, outstanding_balance, " +
        "currency, days_past_due, bucket, stage, expected_credit_loss, model_version) VALUES ('$LOAN', " +
        "'2020-06-30', '2020-06-30', 2009.95, 'CZK', 120, 'CURRENT', 'STAGE_3', 900.00, 'pact-v1')"

    private fun statements() = listOf(
        "INSERT INTO loan_application (id, party_id, requested_amount, currency, nominal_annual_rate, " +
            "term_periods, first_due_date, status, proposed_by) VALUES ('$APP', '$PARTY', 3000.00, 'CZK', " +
            "0.060000, 3, DATE '2020-06-15', 'DISBURSED', 'pact-seed') ON CONFLICT (id) DO NOTHING",
        "INSERT INTO loan (id, application_id, party_id, principal, currency, nominal_annual_rate, term_periods, " +
            "method, first_due_date, disbursed_at) VALUES ('$LOAN', '$APP', '$PARTY', 3000.00, 'CZK', " +
            "0.060000, 3, 'ANNUITY', DATE '2020-06-15', TIMESTAMPTZ '2020-05-15 09:00:00+00') " +
            "ON CONFLICT (id) DO NOTHING",
        installment(1, "2020-06-15", "990.05", "15.00", "3000.00", "2009.95", paidAt = "2020-06-15 09:00:00+00"),
        installment(2, "2020-07-15", "995.00", "10.05", "2009.95", "1014.95"),
        installment(3, "2020-08-15", "1014.95", "5.07", "1014.95", "0.00"),
    )

    @Suppress("LongParameterList")
    private fun installment(
        n: Int,
        due: String,
        principal: String,
        interest: String,
        opening: String,
        closing: String,
        paidAt: String? = null,
    ): String = "INSERT INTO installment (loan_id, number, due_date, currency, opening_balance, principal, " +
        "interest, payment, closing_balance, paid, paid_at) VALUES ('$LOAN', $n, DATE '$due', 'CZK', $opening, " +
        "$principal, $interest, $principal + $interest, $closing, ${paidAt != null}, " +
        "${paidAt?.let { "TIMESTAMPTZ '$it'" } ?: "NULL"}) ON CONFLICT (loan_id, number) DO NOTHING"
}
