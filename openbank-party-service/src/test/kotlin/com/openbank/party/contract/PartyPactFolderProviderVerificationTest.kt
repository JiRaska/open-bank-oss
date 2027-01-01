// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.contract

import au.com.dius.pact.provider.PactVerifyProvider
import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.MessageTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.IgnoreNoPactsToVerify
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactFolder
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.openbank.party.application.port.`in`.DeclareAmlProfileCommand
import com.openbank.party.application.port.`in`.GrantMandateCommand
import com.openbank.party.application.port.`in`.PartyAmlProfileUseCase
import com.openbank.party.application.port.`in`.PartyUseCase
import com.openbank.party.application.port.out.PartyRepository
import com.openbank.party.domain.model.AccountPurpose
import com.openbank.party.domain.model.Address
import com.openbank.party.domain.model.AmlProfileDeclaration
import com.openbank.party.domain.model.AmlStatus
import com.openbank.party.domain.model.ExpectedMonthlyTurnover
import com.openbank.party.domain.model.IncomeSource
import com.openbank.party.domain.model.KycStatus
import com.openbank.party.domain.model.MandateAuthority
import com.openbank.party.domain.model.MandateRole
import com.openbank.party.domain.model.MandateSource
import com.openbank.party.domain.model.MandateStatus
import com.openbank.party.domain.model.Occupation
import com.openbank.party.domain.model.Party
import com.openbank.party.domain.model.PartyActor
import com.openbank.party.domain.model.PartyEvents
import com.openbank.party.domain.model.PartyMandate
import com.openbank.party.domain.model.PartyStatus
import com.openbank.party.domain.model.PartyType
import com.openbank.party.domain.model.PepDeclaration
import com.openbank.party.domain.model.TaxResidency
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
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
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.extension.ExtendWith
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Git-pact provider verification for party-service — the half that actually runs before a merge
 * (issue #2327, gated by `check-pact-provider-replay.py` per #2338).
 *
 * ## Why this exists as a SECOND class rather than a switch on the first one
 *
 * party-service is the provider for four committed pacts, and its only verification class was
 * [PartyEventPactProviderVerificationTest] — `@PactBroker`-sourced and
 * `@EnabledIfSystemProperty(pactbroker.url)`-gated. On a pull request that property is empty
 * (`_service-ci.yml` puts the PR lane on `ubuntu-latest` and blanks `PACT_BROKER_URL` off
 * main-push, because the broker has no public ingress, ADR-0056), so it skipped and all four
 * contracts were replayed only AFTER the merge. A consumer pact cannot catch a wrong request path;
 * only the provider replay can (#2269).
 *
 * **Do not "fix" that by flipping the existing class to `@PactFolder`. That was tried and reverted.**
 * #371 switched it for local-dev ergonomics, and party-service then published no verification result
 * to the broker for any consumer — which is the only thing ADR-0092's `can-i-deploy` reads, so
 * party-service's sandbox auto-deploy hard-blocked for four days with no way to unblock from the
 * consumer side (#1166). The broker class must stay exactly as it is. This class is additive: git
 * source for the PR lane, broker source for the published result. Two `@Provider` classes collide
 * only when BOTH pull from the broker (each fetches every pact it holds); a folder class and a
 * broker class each load their own source, which is the pair openbank-ledger-service carries.
 *
 * ## Upkeep
 *
 * This class is a deliberate duplicate of the broker twin's body: same `@State` handlers, same
 * [PactVerifyProvider] producers, same seeded rows. A change to one belongs in the other, or the
 * same contract passes from git and fails from the broker (or the reverse). The duplication is the
 * conservative choice on purpose — factoring the shared body into a base class would mean editing
 * the class whose last structural change wedged deploys for four days, for a cosmetic gain.
 *
 * ## Both interaction kinds, one class
 *
 * Five HTTP interactions were the original shape (onboarding-service ×4, vop-service ×1); the
 * ADR-0339 B tax-profile legs added interest-service ×2 (party detail + AML profile read), and
 * five message interactions (account-service ×3, kyc-service ×2) — so the target is chosen per
 * interaction in [configureTarget]. The [MessageTestTarget] is package-scoped: the default
 * classpath-wide ClassGraph scan throws on the JDK 25 toolchain.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_party_it")],
)
@TestSecurity(user = "pact-verifier", roles = ["ROLE_KYC"])
@Provider("openbank-party-service")
@PactFolder("../pacts")
@IgnoreNoPactsToVerify(ignoreIoErrors = "true")
class PartyPactFolderProviderVerificationTest {

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @Inject
    lateinit var partyRepository: PartyRepository

    @Inject
    lateinit var partyUseCase: PartyUseCase

    @Inject
    lateinit var partyAmlProfileUseCase: PartyAmlProfileUseCase

    @Inject
    lateinit var vertx: Vertx

    @Inject
    lateinit var testIdentityAssociation: TestIdentityAssociation

    private val objectMapper = jacksonObjectMapper().registerModule(JavaTimeModule())

    /**
     * Bridges a reactive-Panache block into Pact-JVM's synchronous `@State` callback — same fix as
     * `BalancePactProviderVerificationTest.runOnVertxContext`: pact-jvm invokes `@State` methods
     * directly via reflection on the JUnit test thread, which has no Vert.x context, so a bare
     * `runBlocking { partyRepository.save(...) }` throws `IllegalStateException: No current Vertx
     * context found`.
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

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        if (context == null) return
        // Package-scoped scan: the default classpath-wide ClassGraph scan throws on the JDK 25 toolchain.
        context.target = if (context.interaction.isAsynchronousMessage()) {
            MessageTestTarget(listOf("com.openbank.party.contract"))
        } else {
            HttpTestTarget("localhost", testPort.toInt())
        }
        context.addStateChangeHandlers(this)
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext?) {
        // context is null on the @IgnoreNoPactsToVerify dummy invocation — skip gracefully.
        if (context == null) return
        // #8875: the anonymous VoP interaction must be replayed WITHOUT the class-level
        // @TestSecurity identity, or the provider never executes the 401 branch the contract
        // asserts. QuarkusSecurityTestExtension re-applies @TestSecurity before the next
        // invocation, so clearing it here cannot leak into the authenticated interactions.
        // ADR-0279 #3: interest-service's 401 leg keys on the provider state name instead of the
        // description suffix — both shapes clear the identity the same way.
        val anonymous = context.interaction.description.endsWith("no caller identity") ||
            context.interaction.providerStates.any { it.name == NEGATIVE_AUTH_STATE }
        if (anonymous) {
            testIdentityAssociation.setTestIdentity(null)
        }
        // ADR-0340 B1: the tax-facts route's in-code guard admits ONLY the verified
        // service-account-openbank-tax-reporting identity, so the replay must present exactly that
        // (JWT with azp bound to the service-account username, ROLE_API) instead of the class-level
        // pact-verifier identity.
        if (context.interaction.providerStates.any { it.name == PSD2_PAYER_STATE }) {
            testIdentityAssociation.setTestIdentity(verifiedApiIdentity("openbank-psd2"))
        }
        if (context.interaction.providerStates.any { it.name == TAX_FACTS_STATE }) {
            testIdentityAssociation.setTestIdentity(verifiedApiIdentity("openbank-tax-reporting"))
        } else if (context.interaction.providerStates.any { it.name == DOCUMENT_PARTY_STATE }) {
            // Match Document's real OIDC client-credentials read for the unmasked legal address.
            testIdentityAssociation.setTestIdentity(verifiedApiIdentity("openbank-services"))
        }
        if (context.interaction.providerStates.any { it.name == StatutoryRepresentationPactFixture.STATE }) {
            testIdentityAssociation.setTestIdentity(StatutoryRepresentationPactFixture.kybIdentity())
        }
        context.verifyInteraction()
    }

    /**
     * Serves the NEGATIVE interaction of the VoP pact: a party id the bank does not hold must
     * answer 404, not an empty party. The absence IS the state — nothing is seeded, and the id in
     * the pact is one no other state creates — but a handler still has to exist, because pact-jvm
     * fails on an unknown state string before it issues the request at all (#8889).
     */
    @State("no party exists for the id")
    fun noPartyForId() {
        // Deliberately empty. Asserting emptiness here would test the fixture, not the provider.
    }

    @State("no party exists for the KYB mandate principal")
    fun noPartyForKybMandatePrincipal() {
        // The pact uses a dedicated principal id no positive state inserts.
    }

    @State("an active company and natural person exist for a joint KYB mandate")
    fun partiesExistForJointKybMandate() = runOnVertxContext {
        seedMandateParty(KYB_MANDATE_PRINCIPAL_ID, PartyType.COMPANY, "Pact Joint Company a.s.")
        seedMandateParty(KYB_MANDATE_AGENT_ID, PartyType.INDIVIDUAL, "Pact Joint Signatory")
    }

    @State(StatutoryRepresentationPactFixture.STATE)
    fun companyHasVerifiedStatutoryMandates() = runOnVertxContext {
        StatutoryRepresentationPactFixture.seed(partyUseCase, ::seedMandateParty)
    }

    @State(PSD2_PAYER_STATE)
    fun activeIndividualCanPay() = runOnVertxContext {
        seedMandateParty(PSD2_PAYER_ID, PartyType.INDIVIDUAL, "Synthetic Payer")
    }

    private suspend fun seedMandateParty(id: UUID, type: PartyType, name: String) {
        if (partyRepository.findById(id) != null) return
        partyRepository.save(
            Party(
                id = id,
                partyType = type,
                status = PartyStatus.ACTIVE,
                legalName = name,
                tradingName = null,
                dateOfBirth = null,
                nationality = null,
                taxId = null,
                registrationNumber = null,
                email = "$id@pact.openbank.invalid",
                phone = null,
                address = null,
                kycStatus = KycStatus.APPROVED,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
                amlStatus = AmlStatus.CLEARED,
            ),
        )
    }

    @State("a party has been created")
    fun partyHasBeenCreated() {
        // No setup: the message is produced deterministically by the @PactVerifyProvider method below.
    }

    @PactVerifyProvider("a PARTY_CREATED event")
    fun producePartyCreatedEvent(): String {
        // Mirrors PartyEvents.created(party, at): the flat envelope, with
        // enums serialized to their names (partyType -> "INDIVIDUAL", etc.).
        val event = linkedMapOf(
            "eventType" to "PARTY_CREATED",
            "partyId" to UUID.randomUUID(),
            "partyType" to PartyType.INDIVIDUAL,
            "status" to PartyStatus.PENDING_KYC,
            "kycStatus" to KycStatus.NOT_STARTED,
            "legalName" to "Jane Smith",
            "email" to "jane.smith@example.com",
            "occurredAt" to Instant.now(),
        )
        return objectMapper.writeValueAsString(event)
    }

    @State("a party has been updated")
    fun partyHasBeenUpdated() {
        // No setup: produced deterministically by the @PactVerifyProvider method below.
    }

    @PactVerifyProvider("a PARTY_UPDATED event")
    fun producePartyUpdatedEvent(): String {
        val event = linkedMapOf(
            "eventType" to "PARTY_UPDATED",
            "partyId" to UUID.randomUUID(),
            "partyType" to PartyType.INDIVIDUAL,
            "status" to PartyStatus.ACTIVE,
            "kycStatus" to KycStatus.APPROVED,
            "legalName" to "Jane Smith",
            "email" to "jane.smith@example.com",
            "occurredAt" to Instant.now(),
        )
        return objectMapper.writeValueAsString(event)
    }

    @State("a party KYC status has changed")
    fun partyKycStatusHasChanged() {
        // No setup: produced deterministically by the @PactVerifyProvider method below.
    }

    @PactVerifyProvider("a KYC_STATUS_CHANGED event")
    fun produceKycStatusChangedEvent(): String {
        val event = linkedMapOf(
            "eventType" to "KYC_STATUS_CHANGED",
            "partyId" to UUID.randomUUID(),
            "partyType" to PartyType.INDIVIDUAL,
            "status" to PartyStatus.ACTIVE,
            "kycStatus" to KycStatus.APPROVED,
            "legalName" to "Jane Smith",
            "email" to "jane.smith@example.com",
            "occurredAt" to Instant.now(),
        )
        return objectMapper.writeValueAsString(event)
    }

    @State("a sole party mandate has been granted")
    fun solePartyMandateHasBeenGranted() {
        // Message produced deterministically below; no database state is required.
    }

    @PactVerifyProvider("a PARTY_MANDATE_GRANTED event")
    fun producePartyMandateGrantedEvent(): String = objectMapper.writeValueAsString(
        PartyEvents.mandateGranted(
            pactMandate(MandateStatus.ACTIVE),
            Instant.EPOCH,
            PartyActor.system("pact"),
        ).envelope,
    )

    @State("a party mandate has been revoked")
    fun partyMandateHasBeenRevoked() {
        // Revocation is the negative authorization fact: after consumption access crosses 403.
    }

    @PactVerifyProvider("a PARTY_MANDATE_REVOKED event")
    fun producePartyMandateRevokedEvent(): String = objectMapper.writeValueAsString(
        PartyEvents.mandateRevoked(
            pactMandate(MandateStatus.REVOKED),
            Instant.EPOCH,
            PartyActor.system("pact"),
        ).envelope,
    )

    private fun pactMandate(status: MandateStatus) = PartyMandate(
        id = UUID.fromString("e1e1e1e1-f2f2-4a4a-8b8b-c1c1c1c1c1c1"),
        principalPartyId = KYB_MANDATE_PRINCIPAL_ID,
        agentPartyId = KYB_MANDATE_AGENT_ID,
        role = MandateRole.LEGAL_REPRESENTATIVE,
        authority = MandateAuthority.SOLE,
        requiredSignatures = 1,
        source = MandateSource.REGISTRY,
        status = status,
        evidenceRef = "pact:mandate",
        validFrom = Instant.EPOCH,
        validTo = null,
        revokedAt = if (status == MandateStatus.REVOKED) Instant.EPOCH else null,
        revokeReason = if (status == MandateStatus.REVOKED) "pact revocation" else null,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    )

    @State("a party has been erased")
    fun partyHasBeenErased() {
        // No setup: produced deterministically by the @PactVerifyProvider method below.
    }

    @PactVerifyProvider("a PARTY_ERASED event")
    fun producePartyErasedEvent(): String {
        // Mirrors PartyEvents.erased(id, at): the separate, narrower envelope
        // (no partyType/status/kycStatus/legalName/email — those are gone by the time GDPR
        // Art. 17 erasure runs).
        val event = linkedMapOf(
            "eventType" to "PARTY_ERASED",
            "partyId" to UUID.randomUUID(),
            "erasedAt" to Instant.now(),
        )
        return objectMapper.writeValueAsString(event)
    }

    @State("a party exists and can be suspended for KYC expiry")
    fun partyExistsAndCanBeSuspended() = runOnVertxContext {
        // pact-jvm 4.7.3 invokes each @State SETUP callback twice per interaction (visible for
        // EVERY state in this class, not just this one — harmless for the no-op states above, but
        // this one does a real insert with a fixed id, so the second call must be a no-op or it
        // hits the parties_party_id_key unique constraint).
        if (partyRepository.findById(FIXED_PARTY_ID) != null) return@runOnVertxContext
        // Seeds the exact party id PartyServicePactConsumerTest's request path embeds
        // (onboarding-service, issue #468) so PUT /{id}/kyc-status hits a real row.
        partyRepository.save(
            Party(
                id = FIXED_PARTY_ID,
                partyType = PartyType.INDIVIDUAL,
                status = PartyStatus.PENDING_KYC,
                legalName = "Pact Verify Party",
                tradingName = null,
                dateOfBirth = null,
                nationality = null,
                taxId = null,
                registrationNumber = null,
                email = "pact-verify-party@example.com",
                phone = null,
                address = null,
                kycStatus = KycStatus.IN_PROGRESS,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
                amlStatus = AmlStatus.NOT_SCREENED,
            ),
        )
    }

    /**
     * State for vop-service's `PartyNameLookupPactConsumerTest` (issue #2255): hop 2 of the ADR-0171
     * §4 VoP name resolution reads `legalName`/`tradingName` off `GET /api/v1/parties/{id}`, and the
     * adapter falls back to `tradingName` when `legalName` is blank — so both fields must be present
     * and non-blank on the seeded row, unlike [FIXED_PARTY_ID] above which has a null trading name.
     *
     * Seeded as a COMPANY: a party carrying both names is by construction a legal entity, and it
     * keeps this row from colliding with the individual the KYC-expiry state above inserts.
     */
    @State("a party exists with both a legal name and a trading name")
    fun partyExistsWithLegalAndTradingName() = runOnVertxContext {
        // Idempotent for the same reason as the state above: pact-jvm 4.7.3 invokes each @State
        // setup callback twice per interaction, and this one inserts with a fixed id.
        if (partyRepository.findById(VOP_NAME_PARTY_ID) != null) return@runOnVertxContext
        partyRepository.save(
            Party(
                id = VOP_NAME_PARTY_ID,
                partyType = PartyType.COMPANY,
                status = PartyStatus.ACTIVE,
                legalName = "Pact Verify Trading Company a.s.",
                tradingName = "PactVerify",
                dateOfBirth = null,
                nationality = null,
                taxId = null,
                registrationNumber = null,
                email = "pact-verify-vop@example.com",
                phone = null,
                address = null,
                kycStatus = KycStatus.APPROVED,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
                amlStatus = AmlStatus.NOT_SCREENED,
            ),
        )
    }

    /**
     * The document-service render leg: RAMCOVA_SMLOUVA's `{{party.address}}` placeholder is filled
     * from this response, so the pact requires a full postal address (line1, city, postalCode,
     * countryCode). Seeded as a COMPANY — a legal-entity counterparty is the realistic contract
     * render, and it keeps the row clear of the individuals the KYC-expiry and tax-profile states
     * insert. A dedicated id: adding an address to [VOP_NAME_PARTY_ID] would leak a new field into
     * vop's replayed response, which its matchers do not forbid but also did not ask for.
     */
    @State(DOCUMENT_PARTY_STATE)
    fun partyExistsWithRegisteredAddress() = runOnVertxContext {
        // Idempotent for the same reason as the states above: pact-jvm 4.7.3 invokes each @State
        // setup callback twice per interaction, and this one inserts with a fixed id.
        if (partyRepository.findById(DOCUMENT_ADDRESS_PARTY_ID) != null) return@runOnVertxContext
        partyRepository.save(
            Party(
                id = DOCUMENT_ADDRESS_PARTY_ID,
                partyType = PartyType.COMPANY,
                status = PartyStatus.ACTIVE,
                legalName = "Pact Verify Address Company a.s.",
                tradingName = null,
                dateOfBirth = null,
                nationality = null,
                taxId = null,
                registrationNumber = null,
                email = "pact-verify-address@example.com",
                phone = null,
                address = Address(
                    line1 = "Pact Avenue 12",
                    line2 = null,
                    city = "Prague",
                    postalCode = "110 00",
                    countryCode = "CZ",
                ),
                kycStatus = KycStatus.APPROVED,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
                amlStatus = AmlStatus.NOT_SCREENED,
            ),
        )
    }

    @State("an active human mandate exists for an active company")
    fun activeHumanMandateExistsForActiveCompany() {
        partyExistsWithLegalAndTradingName()
        runOnVertxContext {
            if (partyRepository.findById(DELEGATION_ACTOR_ID) == null) {
                partyRepository.save(
                    Party(
                        id = DELEGATION_ACTOR_ID,
                        partyType = PartyType.INDIVIDUAL,
                        status = PartyStatus.ACTIVE,
                        legalName = "Pact Delegation Actor",
                        tradingName = null,
                        dateOfBirth = null,
                        nationality = null,
                        taxId = null,
                        registrationNumber = null,
                        email = "pact-delegation-actor@example.com",
                        phone = null,
                        address = null,
                        kycStatus = KycStatus.APPROVED,
                        createdAt = Instant.now(),
                        updatedAt = Instant.now(),
                        amlStatus = AmlStatus.NOT_SCREENED,
                    ),
                )
            }
            partyUseCase.grantMandate(
                GrantMandateCommand(
                    principalPartyId = VOP_NAME_PARTY_ID,
                    agentPartyId = DELEGATION_ACTOR_ID,
                    role = MandateRole.LEGAL_REPRESENTATIVE,
                    authority = MandateAuthority.SOLE,
                    requiredSignatures = 1,
                    source = MandateSource.REGISTRY,
                    evidenceRef = "synthetic-pact-fixture",
                ),
            )
        }
    }

    companion object {
        private val FIXED_PARTY_ID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")

        /** psd2-service reads the payer name of an active individual (#15016); only its own principal may. */
        private const val PSD2_PAYER_STATE = "an active individual can pay through psd2-service"

        /** Must equal `PaymentPactConsumerTest.PAYER` (openbank-psd2-service). */
        private val PSD2_PAYER_ID = UUID.fromString("c5016003-0000-4000-8000-000000000001")

        /** Must equal `PartyNameLookupPactConsumerTest.PACT_PARTY_ID` (openbank-vop-service). */
        private val VOP_NAME_PARTY_ID = UUID.fromString("b1b1b1b1-c2c2-4d4d-8e8e-f9f9f9f9f9f9")

        /** Must equal `DocumentPartyPactConsumerTest.PACT_PARTY_ID` (openbank-document-service). */
        private val DOCUMENT_ADDRESS_PARTY_ID = UUID.fromString("e2e2e2e2-f3f3-4a4a-9b5b-c6c6c6c6c6c6")
        private val DELEGATION_ACTOR_ID = UUID.fromString("d1d1d1d1-e2e2-4f4f-8a8a-b3b3b3b3b3b3")
        private val KYB_MANDATE_PRINCIPAL_ID = UUID.fromString("c1c1c1c1-d2d2-4e4e-8f8f-a1a1a1a1a1a1")
        private val KYB_MANDATE_AGENT_ID = UUID.fromString("d1d1d1d1-e2e2-4f4f-8a8a-b1b1b1b1b1b1")

        /** Must match PartyTaxProfilePactConsumerTest.PARTY_ID (openbank-interest-service, ADR-0339 B). */
        private val TAX_PROFILE_PARTY_ID = UUID.fromString("61000000-0000-0000-0000-000000000061")

        /** Must match PartyTaxProfilePactConsumerTest.NEGATIVE_AUTH_STATE (ADR-0279 #3 401 leg). */
        private const val NEGATIVE_AUTH_STATE = "no valid caller identity is presented"

        /** Must match TaxReportingPartyPactConsumerTest.STATE (ADR-0340 B1, the TIN boundary). */
        private const val DOCUMENT_PARTY_STATE = "a party exists with a registered address"
        private const val TAX_FACTS_STATE = "a reportable party has declared a tax-residency profile with a TIN"

        /** Must match TaxReportingPartyPactConsumerTest.PARTY_ID. */
        private val TAX_REPORTING_PARTY_ID = UUID.fromString("62000000-0000-0000-0000-000000000062")
    }

    /**
     * The negative state: deliberately seeds NOTHING — see the account-service twin. An unknown
     * party id must answer 404, not a 200 with empty names, which VoP would read as a real "no
     * name held" for the payee.
     */
    @State("no party exists with the unknown id")
    fun noPartyWithUnknownId() {
        // Intentionally empty.
    }

    /**
     * Serves interest-service's ADR-0279 #3 negative leg: the AML-profile read without any caller
     * identity must answer 401. The absence IS the state — the providerStates name is what
     * [verifyPacts] keys its test-identity clearing on — but a handler still has to exist,
     * because pact-jvm fails on an unknown state string before it ever issues the request (#8889).
     */
    @State(NEGATIVE_AUTH_STATE)
    fun noValidCallerIdentityIsPresented() {
        // Intentionally empty; verifyPacts clears the test identity for this interaction.
    }

    /**
     * Seeds the INDIVIDUAL party whose record interest-service's ADR-0339 B tax-profile resolution
     * reads to decide the taxpayer type (pact: "an INDIVIDUAL party owns the account"). The pact
     * pins only id/partyType/status — what the consumer deserializes — so no AML profile is
     * declared here; the derived facts have their own state below. Same findById guard as the
     * states above: pact-jvm 4.7.3 invokes each @State setup twice per interaction.
     */
    @State("an INDIVIDUAL party owns the account")
    fun individualPartyOwnsTheAccount() = runOnVertxContext {
        seedTaxProfileParty()
    }

    /**
     * The same party plus the declared personal AML profile the residency read pins: CZ+DE
     * residencies with a DE TIN, no PEP/US/cash/high-turnover triggers — so riskFactors is empty,
     * reviewStatus STANDARD, fatcaStatus NON_US, crsStatus REPORTABLE, exactly the values the pact
     * binds. The declaration goes through [PartyAmlProfileUseCase.declareAmlProfile] (not a
     * repository insert) so the derived party columns the party-detail endpoint also serves are
     * updated by the same path production uses. Idempotent on the profile, not just the party:
     * each @State setup runs twice per interaction, and a second declaration would bump the
     * version to 2 and fail the pact's `version: 1`.
     */
    @State("an INDIVIDUAL party owns the account with a declared personal AML profile")
    fun individualPartyWithDeclaredAmlProfile() = runOnVertxContext {
        seedTaxProfileParty()
        if (partyAmlProfileUseCase.getAmlProfile(TAX_PROFILE_PARTY_ID) != null) return@runOnVertxContext
        partyAmlProfileUseCase.declareAmlProfile(
            DeclareAmlProfileCommand(
                partyId = TAX_PROFILE_PARTY_ID,
                declaration = AmlProfileDeclaration(
                    purposes = setOf(AccountPurpose.EVERYDAY_BANKING),
                    purposeNote = null,
                    incomeSources = setOf(IncomeSource.EMPLOYMENT),
                    incomeNote = null,
                    occupation = Occupation.EMPLOYED,
                    occupationNote = null,
                    expectedMonthlyTurnover = ExpectedMonthlyTurnover.UP_TO_30K,
                    cashIntensive = false,
                    pep = PepDeclaration(isPep = false, category = null, detail = null),
                    taxResidencies = listOf(TaxResidency("CZ", null), TaxResidency("DE", "123456789")),
                    usPerson = false,
                    truthful = true,
                ),
                declaredBy = "pact-verifier",
            ),
        )
    }

    private suspend fun seedTaxProfileParty() {
        if (partyRepository.findById(TAX_PROFILE_PARTY_ID) != null) return
        partyRepository.save(
            Party(
                id = TAX_PROFILE_PARTY_ID,
                partyType = PartyType.INDIVIDUAL,
                status = PartyStatus.ACTIVE,
                legalName = "Pact Taxperson",
                tradingName = null,
                dateOfBirth = null,
                nationality = null,
                taxId = null,
                registrationNumber = null,
                email = "pact-taxperson@pact.openbank.invalid",
                phone = null,
                address = null,
                kycStatus = KycStatus.APPROVED,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
                amlStatus = AmlStatus.CLEARED,
            ),
        )
    }

    /**
     * Seeds the party + tax-residency profile tax-reporting-service's CRS/FATCA TIN boundary pact
     * pins (pact: "a reportable party has declared a tax-residency profile with a TIN"). DE is
     * declared FIRST because the contract pins taxResidencies[0] = DE + TIN (array matching is
     * ordered and the resource answers in declaration order) — crsStatus REPORTABLE, fatcaStatus
     * NON_US, exactly the values the contract binds. Declared through the use-case (not a repository
     * insert) so the derived party facts update by the production path. Idempotent on the profile:
     * each @State setup runs twice per interaction and a second declaration would bump the version
     * past the pact's 1.
     */
    @State(TAX_FACTS_STATE)
    fun reportablePartyWithTaxResidencyProfile() = runOnVertxContext {
        if (partyRepository.findById(TAX_REPORTING_PARTY_ID) == null) {
            partyRepository.save(
                Party(
                    id = TAX_REPORTING_PARTY_ID,
                    partyType = PartyType.INDIVIDUAL,
                    status = PartyStatus.ACTIVE,
                    legalName = "Pact Tax Resident",
                    tradingName = null,
                    dateOfBirth = null,
                    nationality = null,
                    taxId = null,
                    registrationNumber = null,
                    email = "pact-tax-resident@pact.openbank.invalid",
                    phone = null,
                    address = null,
                    kycStatus = KycStatus.APPROVED,
                    createdAt = Instant.now(),
                    updatedAt = Instant.now(),
                    amlStatus = AmlStatus.CLEARED,
                ),
            )
        }
        if (partyAmlProfileUseCase.getAmlProfile(TAX_REPORTING_PARTY_ID) != null) {
            return@runOnVertxContext
        }
        partyAmlProfileUseCase.declareAmlProfile(
            DeclareAmlProfileCommand(
                partyId = TAX_REPORTING_PARTY_ID,
                declaration = AmlProfileDeclaration(
                    purposes = setOf(AccountPurpose.SAVINGS),
                    purposeNote = null,
                    incomeSources = setOf(IncomeSource.EMPLOYMENT),
                    incomeNote = null,
                    occupation = Occupation.EMPLOYED,
                    occupationNote = null,
                    expectedMonthlyTurnover = ExpectedMonthlyTurnover.UP_TO_30K,
                    cashIntensive = false,
                    pep = PepDeclaration(isPep = false, category = null, detail = null),
                    taxResidencies = listOf(TaxResidency("DE", "123456789"), TaxResidency("CZ", null)),
                    usPerson = false,
                    truthful = true,
                ),
                declaredBy = "pact-verifier",
            ),
        )
    }

    /**
     * The replay identity for the TIN-boundary interaction: the verified service-account JWT the
     * in-code guard admits (#12448 — azp bound to the service-account username, subject present).
     */
    private fun verifiedApiIdentity(clientId: String): QuarkusSecurityIdentity {
        val name = "service-account-$clientId"
        val jwt = object : JsonWebToken {
            private val claims = mapOf(
                "azp" to clientId,
                "preferred_username" to name,
                "sub" to "pact-$clientId-subject",
            )

            override fun getName(): String = name
            override fun getClaimNames(): Set<String> = claims.keys
            override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
        }
        return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
    }
}
