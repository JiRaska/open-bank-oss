// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.contract

import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.IgnoreNoPactsToVerify
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactFilter
import au.com.dius.pact.provider.junitsupport.loader.PactFolder
import com.openbank.sca.application.port.out.ScaChallengeRepository
import com.openbank.sca.domain.model.DynamicLinkingData
import com.openbank.sca.domain.model.ScaChallenge
import com.openbank.sca.domain.model.ScaMethod
import com.openbank.sca.domain.model.ScaPurpose
import com.openbank.sca.domain.model.ScaStatus
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.core.runtime.context.VertxContextSafetyToggle
import io.vertx.core.Vertx
import io.vertx.core.impl.ContextInternal
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.extension.ExtendWith
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Git-pact provider verification for sca-service — the half that actually runs before a merge
 * (issue #2327, gated by `check-pact-provider-replay.py` per #2338). Last provider in that sweep
 * that was unblocked; only the two swift pacts remain, and those are stuck behind #2319.
 *
 * sca-service is the provider for one committed pact: consent-service's
 * `GET /api/v1/sca/challenges/{id}`, which consent-service reads before activating a consent. Its
 * only verification class was [ScaPactProviderVerificationTest] — `@PactBroker`-sourced and
 * `@EnabledIfSystemProperty(pactbroker.url)`-gated. On a pull request that property is empty
 * (`_service-ci.yml` puts the PR lane on `ubuntu-latest` and blanks `PACT_BROKER_URL` off
 * main-push, because the broker has no public ingress, ADR-0056), so it skipped and the contract
 * was replayed only AFTER the merge. A consumer pact cannot catch a wrong request path; only the
 * provider replay can (#2269).
 *
 * ## Additive, not a replacement
 *
 * The broker twin stays as it is: its published verification result is the only thing ADR-0092's
 * `can-i-deploy` reads, and the same swap elsewhere in the fleet blocked deploys for days
 * (party-service #371/#1166, account-service #372/#1166). Git source for the PR lane, broker
 * source for the published result — the pair openbank-ledger-service carries. Two `@Provider`
 * classes collide only when BOTH pull from the broker, since each then fetches every pact it holds.
 *
 * ## What this replay does and does not prove
 *
 * It proves the route exists, answers 200, and returns `id`/`partyId` matching the UUID regex and
 * `purpose`/`status` as strings. It does NOT pin the VALUES of `purpose` and `status`, which are
 * `type` matchers — so a challenge answering with any status verifies green. That is safe here and
 * worth stating why, rather than leaving the next reader to work it out: `ConsentService`
 * .activateConsent fails CLOSED on it (`if (scaChallenge.status != "COMPLETED") throw
 * ConsentScaNotCompletedException`), and `ScaStatus` really does carry `COMPLETED`, so an
 * unexpected status denies activation rather than granting it. The matcher is still weaker than
 * the field deserves; tracked with the other instances on #2425.
 *
 * ## Upkeep
 *
 * A deliberate duplicate of the broker twin's body: same `@State` handler and seeded challenge row.
 * A change to one belongs in the other, or the same contract passes from git and fails from the
 * broker (or the reverse).
 */
@QuarkusTest
@QuarkusTestResource(com.openbank.sca.it.PostgresRedisTestResource::class)
@TestSecurity(user = "pact-verifier", roles = ["ROLE_API", "ROLE_OPERATOR"])
@Provider("openbank-sca-service")
@PactFolder("../pacts")
// The missing-identity interactions (401) are replayed by ScaNegativeAuthProviderVerificationTest, which boots
// without @TestSecurity; under this class's identity they would be authenticated and fail.
@PactFilter("^(?!" + NEGATIVE_AUTH_STATE + "\$).*\$")
@IgnoreNoPactsToVerify(ignoreIoErrors = "true")
class ScaPactFolderProviderVerificationTest {

    companion object {
        const val PENSION_OPERATION_STATE = "a COMPLETED APPROVAL SCA challenge bound to a pension operation exists"
        val PENSION_CHALLENGE_ID: UUID = UUID.fromString("7e5a0001-0000-4000-8000-000000000335")
        val PENSION_PARTY_ID: UUID = UUID.fromString("7e5a0002-0000-4000-8000-000000000335")
        const val PENSION_PAYLOAD_SHA256 = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
        const val PENSION_APPROVAL_REQUEST_ID = "pension-exit:$PENSION_PAYLOAD_SHA256"
        private const val BOUND_CONSENT = "psd2-consent:77777777-7777-7777-7777-777777777777"
        private val BOUND_CONSENT_CHALLENGE_ID = UUID.fromString("99999999-9999-9999-9999-9999999915a6")
        private val CHALLENGE_ID = UUID.fromString("99999999-9999-9999-9999-999999999999")
        private val PARTY_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        private val DELEGATION_CHALLENGE_ID = UUID.fromString("d1e2f3a4-b5c6-4d7e-8f90-1a2b3c4d5e6f")
        private val DELEGATION_PARTY_ID = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")

        // Must match SavingsWithdrawScaPactConsumerTest (openbank-account-service).
        private val SAVINGS_CHALLENGE_ID = UUID.fromString("5a5a5a5a-5a5a-4a5a-8a5a-5a5a5a5a5a5a")
        private val SAVINGS_PARTY_ID = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc")

        // Must match DocumentScaConsumePactConsumerTest (openbank-document-service).
        const val DOCUMENT_SIGNING_STATE =
            "a COMPLETED DOCUMENT_SIGNING SCA challenge bound to a document ceremony exists"
        private val DOCUMENT_CHALLENGE_ID = UUID.fromString("d0c0c0c0-0000-4000-8000-000000000001")
        private val DOCUMENT_PARTY_ID = UUID.fromString("d0c0c0c0-0000-4000-8000-000000000002")
        const val DOCUMENT_SHA256 = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"
        const val DOCUMENT_CEREMONY_ID = "ceremony-doc-0001"
        const val NO_SUCH_CHALLENGE_STATE = "no SCA challenge exists with the requested id"
    }

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @Inject
    lateinit var challengeRepo: ScaChallengeRepository

    @Inject
    lateinit var vertx: Vertx

    @Inject
    lateinit var testIdentityAssociation: TestIdentityAssociation

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        context?.target = HttpTestTarget("localhost", testPort.toInt())
        context?.addStateChangeHandlers(this)
    }

    /**
     * Bridges a reactive-Panache block into Pact-JVM's synchronous `@State` callback. Pact-JVM
     * invokes `@State` methods directly via reflection on the JUnit test thread, which has no
     * Vert.x context — `Panache.withTransaction`/`withSession` (used by [challengeRepo]) requires
     * one, so a bare `runBlocking { challengeRepo.save(...) }` throws `IllegalStateException: No
     * current Vertx context found`. Confirmed live: this silently broke every
     * consent-service<->sca-service pact verification (result 2026-07-14T11:28:06Z) without ever
     * being noticed, because the failure only actually blocks a deploy once `can-i-deploy` is
     * reached. Same fix as balance-service's `BalancePactProviderVerificationTest` (which
     * documents why a plain `vertx.runOnContext { runBlocking { ... } }` is NOT sufficient).
     */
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

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext?) {
        // A pension interaction replays as the pension principal: the consumer scope (ADR-0335)
        // is resolved from the authenticated identity, so `pact-verifier` would be refused.
        if (context != null && context.interaction.providerStates.any { it.name == PENSION_OPERATION_STATE }) {
            testIdentityAssociation.setTestIdentity(PensionPactReplayIdentity.identity)
        }
        if (context?.interaction?.providerStates?.any { it.name == StatutoryApprovalPactFixture.STATE } == true) {
            testIdentityAssociation.setTestIdentity(StatutoryApprovalPactFixture.identity)
        }
        if (context?.interaction?.providerStates?.any { it.name in Psd2ConsentApprovalPactFixture.STATES } == true) {
            testIdentityAssociation.setTestIdentity(Psd2ConsentApprovalPactFixture.identity)
        }
        context?.verifyInteraction()
    }

    /** Nothing to seed: no fixture uses the id the pact asks for. */
    @State("no SCA challenge exists for the id")
    fun stateNoChallengeForId() = Unit

    @State("a PENDING SCA challenge exists")
    fun statePendingChallengeExists() = runOnVertxContext {
        challengeRepo.save(
            ScaChallenge(
                id = CHALLENGE_ID,
                version = challengeRepo.findById(CHALLENGE_ID)?.version ?: 0,
                partyId = PARTY_ID,
                purpose = ScaPurpose.CONSENT_GRANT,
                method = ScaMethod.PUSH_NOTIFICATION,
                status = ScaStatus.PENDING,
                expiresAt = OffsetDateTime.now().plusMinutes(5),
                createdAt = OffsetDateTime.now(),
            ),
        )
        Unit
    }

    /** #15016: consent-service activates a third-party consent only against the id the PSU signed. */
    @State("a COMPLETED SCA challenge signed for a third-party consent exists")
    fun stateBoundConsentChallengeExists() = runOnVertxContext {
        challengeRepo.save(
            ScaChallenge(
                id = BOUND_CONSENT_CHALLENGE_ID,
                version = challengeRepo.findById(BOUND_CONSENT_CHALLENGE_ID)?.version ?: 0,
                partyId = PARTY_ID,
                purpose = ScaPurpose.CONSENT_GRANT,
                method = ScaMethod.PUSH_NOTIFICATION,
                status = ScaStatus.COMPLETED,
                expiresAt = OffsetDateTime.now().plusMinutes(5),
                createdAt = OffsetDateTime.now(),
                completedAt = OffsetDateTime.now(),
                dynamicLinkingData = DynamicLinkingData(
                    amount = null,
                    currency = null,
                    creditorIban = null,
                    creditorName = null,
                    reference = BOUND_CONSENT,
                    approvalRequestId = BOUND_CONSENT,
                ),
            ),
        )
        Unit
    }

    /**
     * The ADR-0232 D4 delegation ceremony's grantor half (issue #2991). Distinct from the consent
     * challenge above in every field the consumer gates on: purpose `DELEGATION_GRANT` (so a
     * consent or payment challenge can never be spent to mint a grant) and status `COMPLETED`
     * (delegation-service refuses anything else), with `consumedAt` null so the pact's second
     * interaction — the compare-and-consume that makes the ceremony single-use — has something
     * left to spend. The fixture reads the current version before `save`, so re-running it resets
     * `consumedAt` and the two interactions do not have to care which order they run in.
     *
     * `dynamicLinkingData` is deliberately null: a delegation challenge links to no operation, and
     * `ScaService.consume` authorises an unlinked challenge exactly when the consume states none —
     * which is why the consumer's request body carries only `partyId`.
     */

    /**
     * State for account-service's `SavingsWithdrawScaPactConsumerTest` (#8345): the owner-approval
     * leg of a savings withdrawal proposal reads the challenge, checks its purpose and party, and
     * consumes it. Seeded COMPLETED with `consumedAt = null`, the same shape the delegation state
     * uses, so the consume interaction has something to spend.
     */
    @State("a COMPLETED SAVINGS_WITHDRAW_APPROVAL SCA challenge exists")
    fun stateCompletedSavingsWithdrawChallengeExists() = runOnVertxContext {
        challengeRepo.save(
            ScaChallenge(
                id = SAVINGS_CHALLENGE_ID,
                version = challengeRepo.findById(SAVINGS_CHALLENGE_ID)?.version ?: 0,
                partyId = SAVINGS_PARTY_ID,
                purpose = ScaPurpose.SAVINGS_WITHDRAW_APPROVAL,
                method = ScaMethod.PUSH_NOTIFICATION,
                status = ScaStatus.COMPLETED,
                expiresAt = OffsetDateTime.now().plusMinutes(5),
                completedAt = OffsetDateTime.now(),
                consumedAt = null,
                createdAt = OffsetDateTime.now(),
            ),
        )
        Unit
    }

    @State(HeldPaymentApprovalPactFixture.STATE)
    fun stateConsumedPaymentApproval() = runOnVertxContext {
        val existing = challengeRepo.findById(HeldPaymentApprovalPactFixture.challengeId)
        challengeRepo.save(HeldPaymentApprovalPactFixture.challenge(existing?.version ?: 0))
        Unit
    }

    @State(HeldPaymentApprovalPactFixture.SESSION_STATE)
    fun stateConsumedSessionPayment() = runOnVertxContext {
        val existing = challengeRepo.findById(HeldPaymentApprovalPactFixture.sessionChallengeId)
        challengeRepo.save(HeldPaymentApprovalPactFixture.sessionChallenge(existing?.version ?: 0))
        Unit
    }

    @State("a COMPLETED DELEGATION_GRANT SCA challenge exists")
    fun stateCompletedDelegationGrantChallengeExists() = runOnVertxContext {
        challengeRepo.save(
            ScaChallenge(
                id = DELEGATION_CHALLENGE_ID,
                version = challengeRepo.findById(DELEGATION_CHALLENGE_ID)?.version ?: 0,
                partyId = DELEGATION_PARTY_ID,
                purpose = ScaPurpose.DELEGATION_GRANT,
                method = ScaMethod.PUSH_NOTIFICATION,
                status = ScaStatus.COMPLETED,
                expiresAt = OffsetDateTime.now().plusMinutes(5),
                completedAt = OffsetDateTime.now(),
                consumedAt = null,
                createdAt = OffsetDateTime.now(),
            ),
        )
        Unit
    }

    /** #15016: psd2-service's consent approvals; see [Psd2ConsentApprovalPactFixture]. */
    @State(Psd2ConsentApprovalPactFixture.INITIATE_STATE, Psd2ConsentApprovalPactFixture.PAYMENT_INITIATE_STATE)
    fun statePsd2MayAskForApproval() = Unit

    @State(Psd2ConsentApprovalPactFixture.UNKNOWN_STATE)
    fun stateNoPsd2ConsentApprovalExists() = Unit

    @State(Psd2ConsentApprovalPactFixture.COMPLETED_STATE)
    fun statePsuApprovedConsent() = runOnVertxContext {
        val version = challengeRepo.findById(Psd2ConsentApprovalPactFixture.completedId)?.version ?: 0
        challengeRepo.save(Psd2ConsentApprovalPactFixture.completed(version))
        Unit
    }

    @State(Psd2ConsentApprovalPactFixture.PAYMENT_COMPLETED_STATE)
    fun statePsuApprovedPayment() = runOnVertxContext {
        val version = challengeRepo.findById(Psd2ConsentApprovalPactFixture.paymentId)?.version ?: 0
        challengeRepo.save(Psd2ConsentApprovalPactFixture.completedPayment(version))
        Unit
    }

    @State(Psd2ConsentApprovalPactFixture.PENDING_STATE)
    fun statePsuHasNotDecided() = runOnVertxContext {
        val version = challengeRepo.findById(Psd2ConsentApprovalPactFixture.pendingId)?.version ?: 0
        challengeRepo.save(Psd2ConsentApprovalPactFixture.pending(version))
        Unit
    }

    @State(Psd2ConsentApprovalPactFixture.REFUSED_STATE)
    fun statePsuRefusedConsent() = runOnVertxContext {
        val version = challengeRepo.findById(Psd2ConsentApprovalPactFixture.refusedId)?.version ?: 0
        challengeRepo.save(Psd2ConsentApprovalPactFixture.refused(version))
        Unit
    }

    @State(StatutoryApprovalPactFixture.STATE)
    fun stateDeviceApprovedStatutoryOperation() = runOnVertxContext {
        val existing = challengeRepo.findById(StatutoryApprovalPactFixture.challengeId)
        challengeRepo.save(StatutoryApprovalPactFixture.challenge(existing?.version ?: 0))
    }

    /**
     * ADR-0335 / #12385 item 3: pension-service's positive consume. Seeded COMPLETED, unconsumed,
     * APPROVAL, with a device-signed `pension-exit:` id, so the consume succeeds ONLY for the
     * pension principal — [verifyPacts] switches the replay identity to it for this state, exactly
     * as production would present it. Constants must match the pension consumer pact.
     */
    @State(PENSION_OPERATION_STATE)
    fun stateCompletedPensionApprovalExists() = runOnVertxContext {
        challengeRepo.save(
            ScaChallenge(
                id = PENSION_CHALLENGE_ID,
                version = challengeRepo.findById(PENSION_CHALLENGE_ID)?.version ?: 0,
                partyId = PENSION_PARTY_ID,
                purpose = ScaPurpose.APPROVAL,
                method = ScaMethod.PUSH_NOTIFICATION,
                status = ScaStatus.COMPLETED,
                expiresAt = OffsetDateTime.now().plusMinutes(5),
                completedAt = OffsetDateTime.now(),
                consumedAt = null,
                dynamicLinkingData = DynamicLinkingData(
                    null,
                    null,
                    null,
                    null,
                    null,
                    approvalRequestId = PENSION_APPROVAL_REQUEST_ID,
                    payloadSha256 = PENSION_PAYLOAD_SHA256,
                ),
                createdAt = OffsetDateTime.now(),
            ),
        )
        Unit
    }

    /**
     * ADR-0169 D2: document-service's document-signing consume. Seeded COMPLETED, unconsumed,
     * DOCUMENT_SIGNING, with the device-signed `documentSha256` + `ceremonyId` pair, so a consume
     * restating the same pair succeeds while any other document hash 409s on the dynamic-linking
     * check without burning the challenge (the state handler re-reads the version, so the second
     * interaction finds it spendable again). A general consumer (`pact-verifier` is not a reserved
     * principal) may spend it: the challenge carries no reserved-namespace approvalRequestId.
     * Constants must match DocumentScaConsumePactConsumerTest (openbank-document-service) — and,
     * per this class's upkeep note, the broker twin below.
     */
    @State(DOCUMENT_SIGNING_STATE)
    fun stateCompletedDocumentSigningChallengeExists() = runOnVertxContext {
        challengeRepo.save(
            ScaChallenge(
                id = DOCUMENT_CHALLENGE_ID,
                version = challengeRepo.findById(DOCUMENT_CHALLENGE_ID)?.version ?: 0,
                partyId = DOCUMENT_PARTY_ID,
                purpose = ScaPurpose.DOCUMENT_SIGNING,
                method = ScaMethod.PUSH_NOTIFICATION,
                status = ScaStatus.COMPLETED,
                expiresAt = OffsetDateTime.now().plusMinutes(5),
                completedAt = OffsetDateTime.now(),
                consumedAt = null,
                dynamicLinkingData = DynamicLinkingData(
                    null,
                    null,
                    null,
                    null,
                    null,
                    documentSha256 = DOCUMENT_SHA256,
                    ceremonyId = DOCUMENT_CEREMONY_ID,
                ),
                createdAt = OffsetDateTime.now(),
            ),
        )
        Unit
    }

    /**
     * document-service's unknown-challenge consume leg. Deliberately no seed: the pact addresses
     * an id this test never creates, and the handler must EXIST (with this exact name, matching
     * DocumentScaConsumePactConsumerTest) because the class-level [PactFilter] drops stateless
     * interactions from the git replay — an interaction that declares no providerState never runs
     * here at all.
     */
    @State(NO_SUCH_CHALLENGE_STATE)
    fun stateNoSuchChallengeExists() {
        // No seed: the requested id is one this provider test never creates.
    }
}
