// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.contract

import au.com.dius.pact.provider.PactVerifyProvider
import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.MessageTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationExtension
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.IgnoreNoPactsToVerify
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactBroker
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.domain.payment.InstructionType
import com.openbank.libs.domain.payment.PaymentRail
import com.openbank.transaction.domain.event.TransactionInitiatedEvent
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.infrastructure.persistence.entity.TransactionEntity
import com.openbank.transaction.infrastructure.persistence.repository.PanacheTransactionRepository
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.core.runtime.context.VertxContextSafetyToggle
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.core.Vertx
import io.vertx.core.impl.ContextInternal
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.TestTemplateInvocationContext
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import javax.sql.DataSource

/**
 * Provider-side verification for BOTH contract kinds published against transaction-service:
 *  - HTTP: `POST /api/v1/transactions` (account-service consumer, ADR-0063 P2 Batch A)
 *  - MESSAGE: the `transaction.initiated` event for fraud screening (fraud-service consumer,
 *    ADR-0092 / ADR-0084 §2)
 *
 * A single `@Provider` test must verify *every* pact the broker returns for this provider, so the
 * target is chosen per interaction in [configureTarget]: a [MessageTestTarget] for async-message
 * interactions, an [HttpTestTarget] for request/response ones. Splitting these into two classes —
 * each with `@PactBroker` and no interaction-type filter — made the HTTP class also pull the message
 * pact and fail its state-change callback with `UnsupportedOperationException`; one class with a
 * dynamic target is the idiomatic pact-jvm fix.
 *
 * Boots Quarkus so the HTTP target hits the live `POST /api/v1/transactions`; `@TestSecurity`
 * matches the endpoint's `@RolesAllowed(Roles.OPERATOR)`. Message interactions need no endpoint —
 * the [PactVerifyProvider] method returns the wire JSON the provider would emit.
 *
 * The negative contract (an authenticated caller without ROLE_OPERATOR must answer 403) is pinned
 * in the git-pact twin `TransactionPactFolderProviderVerificationTest`, which runs on every PR;
 * this class is `pactbroker.url`-gated and would skip exactly where that pin is needed (ADR-0279 #3).
 */
@QuarkusTest
@QuarkusTestResource(com.openbank.transaction.it.PostgresRedpandaTestResource::class)
@QuarkusTestResource(com.openbank.transaction.integration.LedgerWireMockResource::class)
@TestSecurity(user = "pact-verifier", roles = ["ROLE_OPERATOR"])
@Provider("openbank-transaction-service")
@PactBroker(enablePendingPacts = "\${pactbroker.enablePending:true}")
@IgnoreNoPactsToVerify(ignoreIoErrors = "true")
@EnabledIfSystemProperty(named = "pactbroker.url", matches = ".+")
class TransactionPactProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    /** Cleared per interaction for the negative-auth states — see [verifyPacts]. */
    @Inject
    lateinit var testIdentityAssociation: TestIdentityAssociation

    @Inject
    lateinit var transactionRepository: PanacheTransactionRepository

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var vertx: Vertx

    private val objectMapper = jacksonObjectMapper()
        .registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        if (context == null) return
        // Async-message pacts (fraud-service) verify against the @PactVerifyProvider producer; HTTP
        // pacts (account-service) verify against the live endpoint. The package-scoped
        // MessageTestTarget avoids the classpath-wide ClassGraph scan that throws on JDK 25.
        context.target = if (context.interaction.isAsynchronousMessage()) {
            MessageTestTarget(listOf("com.openbank.transaction.contract"))
        } else {
            HttpTestTarget("localhost", testPort.toInt())
        }
        context.addStateChangeHandlers(this)
    }

    @TestTemplate
    @ExtendWith(TransactionPactConsumerScope::class)
    fun verifyPacts(context: PactVerificationContext?) {
        // The four "missing or expired token" interactions expect 401, and the class-level
        // @TestSecurity authenticates EVERY replay as pact-verifier — so without clearing the test
        // identity the provider answers 201 and the contract's whole point is inverted. Measured on
        // the live broker: `{"attribute":"status","description":"expected status of 401 but was
        // 201"}` alongside the MissingStateChangeMethod below (issue #9752).
        //
        // Keyed on the provider STATE, not the description: the state is one shared literal
        // ([NEGATIVE_AUTH_STATE]) while the four descriptions differ per consumer, so a fifth
        // consumer adding the same negative case is covered without touching this line.
        if (context != null && context.interaction.providerStates.any { it.name == NEGATIVE_AUTH_STATE }) {
            testIdentityAssociation.setTestIdentity(null)
        }
        if (context?.interaction?.providerStates?.any { it.name == BILLING_RECORD_ONLY_STATE } == true) {
            testIdentityAssociation.setTestIdentity(BillingRecordOnlyPactFixture.identity())
        }
        if (context?.interaction?.providerStates?.any { it.name == FACTORING_RECORD_ONLY_STATE } == true) {
            testIdentityAssociation.setTestIdentity(FactoringRecordOnlyPactFixture.identity())
        }
        context?.verifyInteraction()
    }

    @State(BILLING_RECORD_ONLY_STATE)
    fun statePostedBillingFeeJournal() = BillingRecordOnlyPactFixture.postedJournal()

    @State(FACTORING_RECORD_ONLY_STATE)
    fun statePostedFactoringFundingJournal() = FactoringRecordOnlyPactFixture.postedJournal()

    /**
     * Serves the negative-auth interactions of the interest, sdd, sepa-payment and swift pacts.
     *
     * On the git-pact side these live in their own class, [TransactionNegativeAuthProviderVerificationTest],
     * which can simply omit `@TestSecurity`; a second `@PactBroker` class is not the equivalent move
     * here, because two broker-sourced classes for one provider each fetch every pact the broker holds
     * (this repo's "one broker-sourced @Provider test per provider" rule, and the
     * `UnsupportedOperationException` this class's own header records). So the broker side serves them
     * in place, with [verifyPacts] clearing the identity per interaction.
     *
     * This class had no handler at all, and it is the one whose results reach the broker: every main
     * push published `success=false`, and `can-i-deploy` blocked interest, sdd and swift — three
     * money-path services — as contract REGRESSIONs from 2026-09-07 (issue #9752).
     */
    @State(NEGATIVE_AUTH_STATE)
    fun stateNoValidM2mIdentity() {
        // Intentionally empty: the state IS the absence of an authenticated identity, and verifyPacts
        // provides that by clearing the test identity before the replay. Declared rather than left
        // implicit because pact-jvm fails the interaction outright when no handler matches the state
        // name — which is exactly what it did here.
    }

    @State("the transaction service is available")
    fun stateServiceAvailable() {
        // TemporalTestResource provides an in-process Temporal server with NoOpPaymentWorkflow
        // registered to return COMPLETED — no per-interaction setup needed here.
    }

    @State("a valid source account exists")
    fun stateValidSourceAccountExists() {
        PactTransactionSeed.resetInitiationState(dataSource)
    }

    /**
     * State for mcp-service's `TransactionListPactConsumerTest` (issue #2255, ADR-0195). No setup:
     * `GET /api/v1/transactions?accountId=` answers 200 with an empty `data` array and a
     * `pagination` envelope for an account that has no rows, and that 200 is the point of the
     * interaction — it proves the listing route exists on the BASE path with `accountId` as a query
     * parameter. A 404 would prove nothing, since Quarkus answers 404 for an absent route too.
     */
    @State("a valid borrower account exists")
    fun stateValidBorrowerAccountExists() {
        // lending-service's BorrowerCreditPactConsumerTest (#8345): the loan disbursement CREDIT,
        // which carries targetAccountId and NO sourceAccountId — hence a state of its own rather
        // than reusing "a valid source account exists", which would be false about this payload.
        // Intentionally empty, for the same reason as the state above: initiateTransaction does not
        // require the account to pre-exist in this test's Postgres, only that the id parses as a
        // UUID. Declared rather than left implicit because pact-jvm passes SILENTLY over an
        // unhandled state name, which is how #468's missing states stayed invisible.
    }

    @State("transaction-service is reachable and holds no transactions for the pact account")
    fun stateNoTransactionsForPactAccount() {
        // Intentionally empty — a fresh Testcontainer DB satisfies it by construction. Declared so
        // the state is an explicit part of the contract; pact-jvm passes silently over an
        // unhandled state name, which is how #468's missing states stayed invisible.
    }

    /**
     * party-service's portability empty-history leg (pact: "no transactions exist for the requested
     * account"). Deliberately no seed: the pact addresses an account id this test never creates.
     * The handler must EXIST (with this exact name, matching PartyTransactionListPactConsumerTest)
     * and live in BOTH provider classes, per this class's keep-in-sync header. Same handler as the
     * folder twin.
     */
    @State("no transactions exist for the requested account")
    fun stateNoTransactionsForRequestedAccount() {
        // No seed: the requested account id is one this provider test never creates.
    }

    /**
     * party-service's GDPR Art. 20 portability leg (ADR-0204 D2): seeds one COMPLETED CREDIT
     * targeting the pact account. Constants must match PartyTransactionListPactConsumerTest
     * (openbank-party-service) — and, per the folder twin's upkeep note, this class must carry
     * the same handler.
     */
    @State("a posted transaction exists for the pact account")
    fun statePostedTransactionForPactAccount() = runOnVertxContext {
        if (transactionRepository.findById(TRANSACTION_ID) != null) return@runOnVertxContext
        val entity = TransactionEntity()
        entity.id = TRANSACTION_ID
        entity.bookingDate = BOOKING_DATE
        entity.referenceNumber = REFERENCE_NUMBER
        entity.type = "CREDIT"
        entity.targetAccountId = PACT_ACCOUNT_ID
        entity.amount = BigDecimal("100.00")
        entity.currencyCode = "CZK"
        entity.baseAmount = BigDecimal("100.00")
        entity.baseCurrencyCode = "CZK"
        entity.status = "COMPLETED"
        entity.description = DESCRIPTION
        entity.valueDate = BOOKING_DATE
        entity.initiatedAt = java.time.Instant.parse("2026-01-15T00:00:00Z")
        entity.completedAt = java.time.Instant.parse("2026-01-15T00:00:01Z")
        entity.idempotencyKey = IDEMPOTENCY_KEY
        Panache.withTransaction {
            transactionRepository.persist(entity)
        }.awaitSuspending()
        Unit
    }

    /** Same bridge as the folder twin: Pact-JVM's `@State` runs on a thread with no Vert.x context. */
    private fun runOnVertxContext(block: suspend () -> Unit) {
        val future = CompletableFuture<Unit>()
        val duplicated = (vertx.orCreateContext as ContextInternal).duplicate()
        VertxContextSafetyToggle.setContextSafe(duplicated, true)
        val dispatcher = Executor { command -> duplicated.runOnContext { command.run() } }.asCoroutineDispatcher()
        CoroutineScope(dispatcher).launch {
            try {
                block()
                future.complete(Unit)
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        }
        future.get(10, TimeUnit.SECONDS)
    }

    @State(PactTransactionSeed.SEEDED_STATE)
    fun stateTransactionForPactAccount() {
        // mcp-service's TransactionListPactConsumerTest (#13225): one real row, so the element shape
        // is compared instead of an empty page matching anything.
        PactTransactionSeed.seed(testPort.toInt())
    }

    @State("transaction-service has initiated a payment transaction")
    fun stateTransactionInitiated() {
        // No setup needed: the message producer below returns a deterministic payload.
    }

    @PactVerifyProvider("a transaction.initiated event for fraud screening")
    fun produceTransactionInitiated(): String {
        val event = TransactionInitiatedEvent(
            aggregateId = UUID.fromString("11111111-1111-1111-1111-111111111111"),
            version = 1L,
            referenceNumber = "TXN-PACT-001",
            type = TransactionType.DEBIT,
            sourceAccountId = UUID.fromString("22222222-2222-2222-2222-222222222222"),
            // ADR-0084 §3 v4: non-null so the fraud-service consumer pact (which now asserts
            // targetAccountId is a present UUID) verifies against a realistic payload.
            targetAccountId = UUID.fromString("33333333-3333-3333-3333-333333333333"),
            amount = BigDecimal("250.00"),
            currencyCode = "CZK",
            rail = PaymentRail.INTERNAL,
            instructionType = InstructionType.ONE_OFF,
            occurredAt = java.time.Instant.parse("2026-01-01T00:00:00Z"),
        )
        return objectMapper.writeValueAsString(event)
    }

    companion object {
        // Must match PartyTransactionListPactConsumerTest (openbank-party-service) and the folder twin.
        val TRANSACTION_ID: UUID = UUID.fromString("88888888-9999-4aaa-bbbb-cccccccccccc")
        val PACT_ACCOUNT_ID: UUID = UUID.fromString("77777777-8888-4999-aaaa-bbbbbbbbbbbb")
        val BOOKING_DATE: java.time.LocalDate = java.time.LocalDate.parse("2026-01-15")
        const val REFERENCE_NUMBER = "TXN-PARTY-PACT-001"
        const val DESCRIPTION = "pact portability fixture"
        const val IDEMPOTENCY_KEY = "pact-portability-001"
    }
}

internal class TransactionPactConsumerScope : PactVerificationInvocationContextProvider() {
    override fun provideTestTemplateInvocationContexts(
        context: ExtensionContext,
    ): Stream<TestTemplateInvocationContext> {
        val contexts = super.provideTestTemplateInvocationContexts(context)
        val consumer = System.getProperty("pactbroker.consumers") ?: return contexts
        // Pact JVM publishes exceptions from an invoked test. Inspect all Pact
        // contexts before JUnit starts any test, including against an older runtime.
        val scoped = contexts.use { it.toList() }
        val correctConsumer = scoped.all { it is PactVerificationExtension && it.pact.consumer.name == consumer }
        check(scoped.isNotEmpty() && correctConsumer) {
            "Pact Broker returned no verifiable interactions or interactions outside the requested consumer"
        }
        return scoped.stream()
    }
}
