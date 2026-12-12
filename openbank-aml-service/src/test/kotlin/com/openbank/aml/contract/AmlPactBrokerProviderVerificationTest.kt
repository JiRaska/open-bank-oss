// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.aml.contract

import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.IgnoreNoPactsToVerify
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactBroker
import com.openbank.aml.infrastructure.persistence.entity.AmlCaseEntity
import com.openbank.aml.infrastructure.persistence.repository.AmlCaseRepositoryImpl
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.quarkus.vertx.core.runtime.context.VertxContextSafetyToggle
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.core.Vertx
import io.vertx.core.internal.ContextInternal
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.ExtendWith
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Broker-side provider verification for aml-service, published-result counterpart to
 * [AmlPactProviderVerificationTest].
 *
 * **Why this exists.** aml-service had only a `@PactFolder` class, which replays the committed
 * pact from disk and never contacts the broker — so aml-service has **never published a version
 * on main**. `pact-verification-reconcile.yml` says so in as many words on every run:
 *
 * ```
 * NO main VERSION, not dispatching: openbank-aml-service has never published a version on
 * main, so its consumers (openbank-fx-service) read as unverified
 * ```
 *
 * and then finishes with "every provider has verified its consumers' latest pacts — nothing to
 * do". The consequence is not a delay that clears itself: `can-i-deploy` sees no verified pact
 * between fx-service and the aml-service running in the environment, and **blocks every
 * fx-service deploy, permanently**. Measured on 2026-08-02: the fx inverse-pair fix (#3189)
 * merged green and could not reach the sandbox at all, on two separate auto-deploy runs.
 *
 * A `@PactFolder` replay is the right PR-lane gate (ADR-0063: zero infra, always runs) but it
 * cannot publish a result, and `can-i-deploy` only reads published results. The two classes
 * answer different questions and the service needs both.
 *
 * **Why a second `@Provider("openbank-aml-service")` class is safe here.** The footgun
 * `rules.yaml`/ADR-0029 D3 warns about is two BROKER-sourced classes both pulling every pact for
 * one provider, or HTTP and MESSAGE targets fighting over the same `@BeforeEach`. This is the
 * sanctioned pair CLAUDE.md documents — a `@PactFolder` class plus a `@PactBroker` class gated on
 * `pactbroker.url` — exactly as openbank-ledger-service already carries. aml-service has no
 * message-consumer contracts and both classes use [HttpTestTarget] exclusively, so verifying the
 * same interaction from two sources is at worst redundant, never colliding.
 *
 * Gated on `pactbroker.url`: skipped locally and on the PR lane, where `_service-ci.yml` blanks
 * `PACT_BROKER_URL` (the broker has no public ingress, ADR-0056). It runs on main-push, where
 * `PUBLISH_RESULTS=true`, which is the whole point — that run is what creates the main version
 * the reconciler is looking for.
 *
 * **Every state its git-pact counterpart handles must be handled here too.** The broker serves
 * EVERY consumer's pact for this provider, not just the one in `pacts/`; a missing state fails
 * with MissingStateChangeMethod, publishes as a FAILURE, and then blocks deploys on a pair that
 * is otherwise healthy — turning this fix into the very problem it removes.
 */
@QuarkusTest
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-admin-ui"),
        Claim(key = "sub", value = "pact-verifier"),
        Claim(key = "preferred_username", value = "pact-verifier"),
    ],
)
@QuarkusTestResource(com.openbank.aml.it.PostgresRedisTestResource::class)
@TestSecurity(user = "pact-verifier", roles = ["ROLE_OPERATOR", "ROLE_COMPLIANCE"])
@Provider("openbank-aml-service")
@PactBroker
@IgnoreNoPactsToVerify(ignoreIoErrors = "true")
@EnabledIfSystemProperty(named = "pactbroker.url", matches = ".+")
class AmlPactBrokerProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @Inject
    lateinit var testIdentityAssociation: TestIdentityAssociation

    @Inject
    lateinit var caseRepository: AmlCaseRepositoryImpl

    @Inject
    lateinit var vertx: Vertx

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        context?.target = HttpTestTarget("localhost", testPort.toInt())
        context?.addStateChangeHandlers(this)
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext?) {
        // The missing-identity interactions expect 401. Class-level @TestSecurity otherwise
        // authenticates every broker replay, including those, and would answer as if signed in.
        if (context != null && context.interaction.providerStates.any { it.name == NEGATIVE_AUTH_STATE }) {
            testIdentityAssociation.setTestIdentity(null)
        }
        context?.verifyInteraction()
    }

    @State(NEGATIVE_AUTH_STATE)
    fun stateNoValidM2mIdentity() {
        // verifyPacts clears the authenticated test identity for this interaction.
    }

    /**
     * Mirrors [AmlPactProviderVerificationTest.stateNoExistingCaseForIdempotencyKey] verbatim, and
     * is intentionally a no-op for the same reason: a fresh Testcontainer Postgres + Valkey carry
     * neither the case row nor the Redis idempotency entry, so `AmlCaseService.createCase` takes
     * the create branch and answers 201.
     *
     * Seeding the other direction from here is not merely unnecessary but unsafe — both stores are
     * reached through `suspend` reactive APIs that cannot be driven from a plain JUnit state-change
     * callback without a Vert.x context (the HR000068 trap).
     */
    @State("no AML case exists for the FX conversion idempotency key")
    fun stateNoExistingCaseForIdempotencyKey() {
        // Intentionally empty — see the KDoc above.
    }

    /** Mirrors [AmlPactProviderVerificationTest.stateNoCaseExistsWithRequestedId] verbatim. */
    @State("no AML case exists with the requested id")
    fun stateNoCaseExistsWithRequestedId() {
        // No seed: the requested case id is one this provider test never creates.
    }

    /**
     * Mirrors [AmlPactProviderVerificationTest.stateCaseExistsForPactParty] verbatim — same seed,
     * same constants, same Vert.x-context bridge (the broker twin must carry every @State the
     * folder twin has, or the broker replay fails with MissingStateChangeMethod).
     */
    @State("an AML case exists for the pact party")
    fun stateCaseExistsForPactParty() = runOnVertxContext {
        // Idempotence guard as in the folder twin — pact-jvm 4.7.3 invokes @State twice.
        if (caseRepository.findById(CASE_ID) != null) return@runOnVertxContext
        val entity = AmlCaseEntity()
        entity.caseId = CASE_ID
        entity.idempotencyKey = IDEMPOTENCY_KEY
        entity.partyId = PACT_PARTY_ID
        entity.customerReference = CUSTOMER_REFERENCE
        entity.screeningType = "TRANSACTION_MONITORING"
        entity.riskLevel = "HIGH"
        entity.status = "OPEN"
        entity.alertCode = "PACT-ALERT-001"
        entity.alertDetail = "pact fixture"
        entity.matchedEntity = null
        entity.decisionReason = null
        entity.assignedAnalyst = null
        entity.decidedBy = null
        entity.screenedAt = Instant.parse("2026-01-15T00:00:00Z")
        entity.decidedAt = null
        entity.createdAt = Instant.parse("2026-01-15T00:00:00Z")
        entity.updatedAt = Instant.parse("2026-01-15T00:00:00Z")
        Panache.withTransaction {
            caseRepository.persist(entity)
        }.awaitSuspending()
        Unit
    }

    /** Same Vert.x-context bridge as the folder twin — see its KDoc. */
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

    private companion object {
        /** Must match AgentAmlReadPactConsumerTest (openbank-agent-service) and the folder twin. */
        private val CASE_ID: UUID = UUID.fromString("2a2a2a2a-2a2a-4a2a-8a2a-2a2a2a2a2a2a")
        private val PACT_PARTY_ID: UUID = UUID.fromString("1b1b1b1b-1b1b-4b1b-8b1b-1b1b1b1b1b1b")
        const val IDEMPOTENCY_KEY = "pact-agent-aml-001"
        const val CUSTOMER_REFERENCE = "pact-agent-aml-ref"
    }
}
