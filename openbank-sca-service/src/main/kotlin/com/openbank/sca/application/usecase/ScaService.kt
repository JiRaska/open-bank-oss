// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.sca.application.port.`in`.ConsumeScaCommand
import com.openbank.sca.application.port.`in`.ConsumeScaUseCase
import com.openbank.sca.application.port.`in`.EnrollDeviceCommand
import com.openbank.sca.application.port.`in`.EnrollDeviceUseCase
import com.openbank.sca.application.port.`in`.GetScaUseCase
import com.openbank.sca.application.port.`in`.InitiateScaCommand
import com.openbank.sca.application.port.`in`.InitiateScaUseCase
import com.openbank.sca.application.port.`in`.ListDevicesQuery
import com.openbank.sca.application.port.`in`.ListDevicesUseCase
import com.openbank.sca.application.port.`in`.RecordDeviceDecisionCommand
import com.openbank.sca.application.port.`in`.RecordDeviceDecisionUseCase
import com.openbank.sca.application.port.`in`.RevocationMode
import com.openbank.sca.application.port.`in`.RevokeDeviceCommand
import com.openbank.sca.application.port.`in`.RevokeDeviceUseCase
import com.openbank.sca.application.port.`in`.VerifyScaCommand
import com.openbank.sca.application.port.`in`.VerifyScaUseCase
import com.openbank.sca.application.port.out.DeviceAssertionVerifier
import com.openbank.sca.application.port.out.EnrolledDeviceRepository
import com.openbank.sca.application.port.out.OtpGenerator
import com.openbank.sca.application.port.out.OtpStore
import com.openbank.sca.application.port.out.PartyTypeLookup
import com.openbank.sca.application.port.out.ScaChallengeRepository
import com.openbank.sca.application.port.out.ScaDecisionStore
import com.openbank.sca.application.port.out.ScaIdempotencyStore
import com.openbank.sca.application.port.out.StepUpRevocationOutcome
import com.openbank.sca.domain.model.ConsumerScope
import com.openbank.sca.domain.model.DeviceApprovalDecision
import com.openbank.sca.domain.model.DeviceDecisionType
import com.openbank.sca.domain.model.DeviceRevocationRefusal
import com.openbank.sca.domain.model.DynamicLinkingData
import com.openbank.sca.domain.model.EnrolledDevice
import com.openbank.sca.domain.model.MAX_AMOUNT_INTEGER_DIGITS
import com.openbank.sca.domain.model.MAX_AMOUNT_LENGTH
import com.openbank.sca.domain.model.REQUEST_LINKED_PURPOSES
import com.openbank.sca.domain.model.ReservedNamespace
import com.openbank.sca.domain.model.ScaChallenge
import com.openbank.sca.domain.model.ScaMethod
import com.openbank.sca.domain.model.ScaPurpose
import com.openbank.sca.domain.model.ScaStatus
import com.openbank.sca.domain.model.canonicalAmount
import com.openbank.sca.domain.model.dynamicLinkingPayload
import com.openbank.sca.domain.model.signedByApproval
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A caller asked for an SCA method this deployment cannot deliver (#8432).
 *
 * Today that is only [ScaMethod.TOTP]: `initiate` generated a code and stored it, and then sent it
 * absolutely nowhere — there is no transport for it. The challenge that came back could never be
 * satisfied by the customer, so whatever it was authorising (a payment, a consent, a card action)
 * simply could not proceed. Refusing the request is the honest answer; silently minting a dead
 * challenge is not.
 *
 * This is NOT an authentication bypass and was never one: `ScaChallenge.fail` caps attempts, so an
 * undelivered code could not be brute-forced within the challenge's life. It is a
 * denial-of-authorisation path, reachable by anyone who can call `initiate`, because
 * `preferredMethod` was taken from the request verbatim.
 */
class ScaMethodNotDeliverableException(method: ScaMethod) :
    RuntimeException("SCA method $method cannot be delivered by this deployment")

/**
 * SCA methods this deployment has no transport for.
 *
 * `TOTP` is the whole of it. `PUSH_NOTIFICATION` and `BIOMETRIC` reach the customer's enrolled
 * device through notification-service; there is no SMS transport in the fleet, and delivering a
 * one-time code by push to the very device making the request is not a second factor. Adding real
 * OTP delivery is a security decision, not a wiring job (#8432) — until it is made, the method
 * stays refused rather than half-working.
 */
private val UNDELIVERABLE_METHODS = setOf(ScaMethod.TOTP)

/** Column width of `sca_challenges.dynamic_approval_request_id` (V17). */
const val MAX_APPROVAL_REQUEST_ID = 160

class ScaChallengeNotFoundException(id: UUID) : RuntimeException("SCA challenge not found: $id")
class ScaChallengeExpiredException(id: UUID) : RuntimeException("SCA challenge expired: $id")
class ScaChallengeMaxAttemptsException(id: UUID) : RuntimeException("Max attempts exceeded for challenge: $id")
class ScaVerificationFailedException(id: UUID) : RuntimeException("SCA verification failed for challenge: $id")
class ScaChallengeNotAwaitingException(id: UUID) : RuntimeException("SCA challenge is not awaiting a decision: $id")

/**
 * [status] is the challenge's status at the refusal: PENDING means "not decided yet" (a poller may
 * keep waiting), anything else is final (denied, failed, cancelled).
 */
class ScaChallengeNotApprovedException(id: UUID, val status: ScaStatus? = null) :
    RuntimeException("SCA challenge is not approved: $id")
class ScaChallengeAlreadyConsumedException(id: UUID) : RuntimeException("SCA challenge already consumed: $id")
class ScaChallengePartyMismatchException(id: UUID) : RuntimeException("SCA challenge belongs to another party: $id")
class ScaConsumerScopeViolationException(id: UUID) :
    RuntimeException("SCA challenge is outside this consumer's scope: $id")

/** ADR-0335 D1 / ADR-0385 D3: a scoped consumer tried to raise a challenge outside its namespace. */
class ScaInitiateScopeViolationException(purpose: ScaPurpose) :
    RuntimeException("This consumer may not initiate a $purpose challenge in this namespace")
class ScaDynamicLinkingMismatchException(id: UUID) :
    RuntimeException("Operation does not match what the device signed for challenge: $id")
class DeviceNotEnrolledException(credentialId: String) :
    RuntimeException("Device credential not enrolled: $credentialId")
class DeviceRevokedException(credentialId: String) : RuntimeException("Device credential is revoked: $credentialId")
class DeviceOwnershipMismatchException(credentialId: String) :
    RuntimeException("Device credential does not belong to the challenge party: $credentialId")
class CredentialAlreadyEnrolledException(credentialId: String) :
    RuntimeException("Credential '$credentialId' is already enrolled and cannot be replaced")
class InvalidDeviceAssertionException(id: UUID) : RuntimeException("Invalid device assertion for challenge: $id")

/**
 * ADR-0385 D2.3: a device enrolled less than [MIN_APPROVING_DEVICE_AGE] ago cannot approve one of
 * [AGED_DEVICE_PURPOSES] — a freshly (re-)enrolled device is what an account takeover produces first,
 * and connecting an assistant or revoking the owner's real device is what it would do next.
 */
class DeviceTooRecentlyEnrolledException(credentialId: String) :
    RuntimeException("Device credential enrolled too recently to approve this operation: $credentialId")

private const val MIN_APPROVING_DEVICE_AGE_HOURS = 72L

/** Minimum age of the approving device for [AGED_DEVICE_PURPOSES] (ADR-0385 D2.3). */
val MIN_APPROVING_DEVICE_AGE: java.time.Duration = java.time.Duration.ofHours(MIN_APPROVING_DEVICE_AGE_HOURS)

/** Purposes only a device older than [MIN_APPROVING_DEVICE_AGE] may approve. */
val AGED_DEVICE_PURPOSES: Set<ScaPurpose> = setOf(ScaPurpose.MCP_CLIENT_CONNECT, ScaPurpose.DEVICE_REVOCATION)

/**
 * #10281 item 1: a device credential may only be enrolled to a natural person. Carries the party
 * type the register answered (null when the register has no such party) — never the party's name.
 */
class NonNaturalPersonEnrolmentException(partyId: UUID, partyType: String?) :
    RuntimeException(
        "Device enrolment refused: party $partyId is not a natural person (type=${partyType ?: "unknown"})",
    )

/** The party register could not be asked; enrolment fails closed rather than enrolling blind. */
class PartyRegisterUnavailableException(cause: Throwable) :
    RuntimeException("Party register unavailable; device enrolment refused", cause)

/** Register types that denote a natural person. A sole trader IS a person trading under a name. */
private val NATURAL_PERSON_TYPES = setOf("INDIVIDUAL", "SOLE_TRADER")

@ApplicationScoped
// One use-case interface per operation keeps callers narrow; the aggregate implementation
// crosses the function-count threshold by design.
@Suppress("TooManyFunctions", "LongParameterList")
class ScaService(
    private val repository: ScaChallengeRepository,
    private val otpGenerator: OtpGenerator,
    private val otpStore: OtpStore,
    private val notificationDispatchGuard: NotificationDispatchGuard,
    private val idempotencyStore: ScaIdempotencyStore,
    private val enrolledDeviceRepository: EnrolledDeviceRepository,
    private val decisionStore: ScaDecisionStore,
    private val assertionVerifier: DeviceAssertionVerifier,
    private val partyTypeLookup: PartyTypeLookup,
    private val objectMapper: ObjectMapper,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.sca.idempotency-ttl-seconds", defaultValue = "300")
    private val idempotencyTtlSeconds: Long,
    private val clock: Clock,
) : InitiateScaUseCase,
    VerifyScaUseCase,
    GetScaUseCase,
    EnrollDeviceUseCase,
    RecordDeviceDecisionUseCase,
    ListDevicesUseCase,
    ConsumeScaUseCase,
    RevokeDeviceUseCase {

    @Inject
    constructor(
        repository: ScaChallengeRepository,
        otpGenerator: OtpGenerator,
        otpStore: OtpStore,
        notificationDispatchGuard: NotificationDispatchGuard,
        idempotencyStore: ScaIdempotencyStore,
        enrolledDeviceRepository: EnrolledDeviceRepository,
        decisionStore: ScaDecisionStore,
        assertionVerifier: DeviceAssertionVerifier,
        partyTypeLookup: PartyTypeLookup,
        objectMapper: ObjectMapper,
        metrics: DomainMetrics,
        @ConfigProperty(name = "openbank.sca.idempotency-ttl-seconds", defaultValue = "300")
        idempotencyTtlSeconds: Long,
    ) : this(
        repository,
        otpGenerator,
        otpStore,
        notificationDispatchGuard,
        idempotencyStore,
        enrolledDeviceRepository,
        decisionStore,
        assertionVerifier,
        partyTypeLookup,
        objectMapper,
        metrics,
        idempotencyTtlSeconds,
        Clock.systemUTC(),
    )

    override suspend fun initiate(command: InitiateScaCommand): ScaChallenge {
        val now = OffsetDateTime.now(clock)
        // `preferredMethod` comes straight off the request body, so the caller — not this service —
        // chose it. Refuse anything with no delivery path before a challenge exists, rather than
        // saving one nobody can ever complete (#8432).
        val method = command.preferredMethod ?: ScaMethod.PUSH_NOTIFICATION
        if (method in UNDELIVERABLE_METHODS) throw ScaMethodNotDeliverableException(method)
        requireBoundedAmount(command)
        requireApprovalLinking(command)
        requireMcpConnectLinking(command)
        requireDeviceRevocationLinking(command)
        // After the shape checks: a malformed request is a 400 whoever sends it.
        requireInitiateScope(command)
        // After the scope: a consumer that may not raise this purpose is told that first.
        requireSignedRequestLinking(command)
        val ttlSeconds = 300L
        // An approval is stored as it is signed: the text a device reads back is the text it signs.
        val linking = command.dynamicLinkingData
            ?.let { if (command.purpose == ScaPurpose.APPROVAL) it.signedByApproval() else it }
        val idempotencyKey = buildIdempotencyKey(command.copy(dynamicLinkingData = linking), method)

        idempotencyStore.get(idempotencyKey)?.let { existingId ->
            // Only replay an idempotent challenge while it is still actionable. A rapid
            // double-submit of the SAME request (before any decision is recorded) must dedupe to
            // one challenge — but a fresh attempt made AFTER the previous identical challenge
            // resolved, was consumed, expired, or already carries a (write-once) device decision
            // is a NEW authorisation and must mint a new challenge. Otherwise initiate() hands
            // back a spent challenge and the very next recordDecision() throws
            // ScaChallengeNotAwaitingException → 409 ("not awaiting a decision") — exactly what
            // repeating the same payment within the TTL hit (sign succeeds once, payment fails or
            // the challenge is consumed, every retry then 409s on the reused challenge).
            repository.findById(UUID.fromString(existingId))?.let { existing ->
                if (existing.isReplayable(now) && decisionStore.find(existing.id) == null) {
                    return existing
                }
            }
        }

        val challenge = ScaChallenge(
            partyId = command.partyId,
            purpose = command.purpose,
            method = method,
            expiresAt = now.plusSeconds(ttlSeconds),
            dynamicLinkingData = linking,
            redirectUrl = command.redirectUrl,
            createdAt = now,
            onBehalfOfPartyId = command.onBehalfOfPartyId,
        )

        val saved = repository.save(challenge)
        metrics.scaChallengeIssued(challenge.method.name)

        idempotencyStore.save(idempotencyKey, saved.id, minOf(ttlSeconds, idempotencyTtlSeconds))

        when (method) {
            ScaMethod.TOTP -> {
                val otp = otpGenerator.generate()
                otpStore.store(saved.id, otp, ttlSeconds)
            }

            ScaMethod.PUSH_NOTIFICATION, ScaMethod.BIOMETRIC -> {
                notificationDispatchGuard.sendPushNotification(
                    command.partyId,
                    saved.id,
                    buildPushMessage(command.purpose, command.dynamicLinkingData),
                    command.dynamicLinkingData?.approvalRequestId.takeIf {
                        command.purpose == ScaPurpose.MCP_CLIENT_CONNECT
                    },
                )
            }
        }

        return saved
    }

    override suspend fun verify(command: VerifyScaCommand): ScaChallenge {
        val now = OffsetDateTime.now(clock)
        val challenge = repository.findById(command.challengeId)
            ?: throw ScaChallengeNotFoundException(command.challengeId)

        if (challenge.isExpired(now)) throw ScaChallengeExpiredException(command.challengeId)
        if (!challenge.canAttempt(now)) throw ScaChallengeMaxAttemptsException(command.challengeId)

        return when (challenge.method) {
            ScaMethod.TOTP -> verifyOtp(challenge, command, now)

            // Decoupled methods (ADR-0021): never auto-approve. The authentication happened
            // out-of-band on the enrolled device; we consult the signature-verified decision
            // recorded by recordDecision(). No decision yet => the challenge stays PENDING
            // (no attempt consumed) — "not yet approved", strictly safer than a bypass (audit K2).
            ScaMethod.PUSH_NOTIFICATION, ScaMethod.BIOMETRIC -> verifyDecoupled(challenge, now).also {
                if (it.status == ScaStatus.FAILED) throw ScaVerificationFailedException(it.id)
            }
        }
    }

    private suspend fun verifyOtp(
        challenge: ScaChallenge,
        command: VerifyScaCommand,
        now: OffsetDateTime,
    ): ScaChallenge {
        val otp = command.otp ?: throw IllegalArgumentException("OTP required for ${challenge.method}")
        return if (otpStore.verify(command.challengeId, otp)) {
            otpStore.invalidate(command.challengeId)
            repository.save(challenge.complete(now)).also { recordResolution(it) }
        } else {
            repository.save(challenge.fail("Invalid OTP", now)).also {
                recordResolution(it)
                if (it.status == ScaStatus.FAILED) throw ScaVerificationFailedException(command.challengeId)
            }
        }
    }

    /**
     * Applies the recorded device decision, if there is one. A denial is an outcome, not an error: the
     * caller gets the FAILED challenge and gives its own endpoint's answer for "not approved".
     */
    private suspend fun verifyDecoupled(challenge: ScaChallenge, now: OffsetDateTime): ScaChallenge {
        val decision = decisionStore.find(challenge.id) ?: return challenge // PENDING — awaiting device
        // #10281 item 3: the resolved challenge row itself names the decider, so an audit of the
        // record alone answers "who approved" — the Redis decision expires with the challenge.
        val attributed = challenge.copy(
            decidedByPartyId = decision.decidingPartyId ?: challenge.partyId,
            decidedByCredentialId = decision.credentialId,
        )
        return when (decision.decision) {
            DeviceDecisionType.APPROVED -> repository.save(attributed.complete(now)).also { recordResolution(it) }

            DeviceDecisionType.DENIED -> repository.save(attributed.deny(now)).also { recordResolution(it) }
        }
    }

    /**
     * Emit the `openbank.sca.completions` counter once a challenge reaches a **terminal** state,
     * reading the outcome from the persisted challenge (ADR-0077 / ADR-0079). A still-PENDING
     * challenge (e.g. a failed-but-retryable OTP attempt, or an undecided decoupled push) is not a
     * resolution and is not counted. Only low-cardinality tags: the closed `ScaMethod` enum + a
     * closed outcome set — never a challenge id or party id.
     */
    private fun recordResolution(challenge: ScaChallenge) {
        val outcome = when (challenge.status) {
            ScaStatus.COMPLETED -> "completed"
            ScaStatus.FAILED -> "failed"
            ScaStatus.EXPIRED -> "expired"
            ScaStatus.CANCELLED -> "cancelled"
            ScaStatus.PENDING -> return // not yet resolved
        }
        metrics.scaChallengeResolved(challenge.method.name, outcome)
    }

    override suspend fun enroll(command: EnrollDeviceCommand): EnrolledDevice {
        // #10281 item 1: checked BEFORE the idempotent early-return below, so re-enrolling a
        // credential that an entity already holds (from before this guard) is refused as well.
        val partyType = try {
            partyTypeLookup.partyType(command.partyId)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            throw PartyRegisterUnavailableException(e)
        }
        if (partyType !in NATURAL_PERSON_TYPES) throw NonNaturalPersonEnrolmentException(command.partyId, partyType)
        enrolledDeviceRepository.findByCredentialId(command.credentialId)?.let { existing ->
            if (existing.partyId == command.partyId && existing.revokedAt == null) return existing
            throw CredentialAlreadyEnrolledException(command.credentialId)
        }
        val now = OffsetDateTime.now(clock)
        val device = EnrolledDevice(
            partyId = command.partyId,
            credentialId = command.credentialId,
            publicKeySpkiB64 = command.publicKeySpkiB64,
            algorithm = command.algorithm,
            createdAt = now,
        )
        // The device row and its DEVICE_ENROLLED event commit in ONE transaction (#8679). They
        // used to be two — `enrolledDeviceRepository.save(...)` followed by
        // `outboxRepository.save(...)`, each opening its own `Panache.withTransaction`, measured
        // as xmin 751 vs 752 — so a crash in between enrolled the device and lost the event with
        // nothing to retry it. Decision acceptance has its own atomic outbox write.
        return try {
            enrolledDeviceRepository.saveWithOutbox(
                device,
                OutboxMessage(
                    aggregateId = device.partyId,
                    eventType = DEVICE_ENROLLED_EVENT_TYPE,
                    payload = objectMapper.writeValueAsString(
                        mapOf(
                            // The discriminator MUST be in the payload body, not only in the outbox
                            // column: every consumer of these topics receives the serialized payload
                            // alone and switches on `eventType`. party-service and kyc-service both
                            // embed it (PartyEvent.kt, KycEvent.kt); this publisher did not, so
                            // onboarding-service's `parseScaEvent` read "" and fell to `else -> null`,
                            // discarding the message on the quiet path (`?: return`, no log, no error).
                            // Result: DEVICE_ENROLLED had never once been projected — 15 events
                            // published and SENT, and every onboarding_records row still read
                            // sca_enrolled=false / device_count=0, with 11 parties genuinely enrolled
                            // (measured on the sandbox 2026-08-13, issue #4353).
                            "eventType" to DEVICE_ENROLLED_EVENT_TYPE,
                            "deviceId" to device.id.toString(),
                            "partyId" to device.partyId.toString(),
                            "credentialId" to device.credentialId,
                            "algorithm" to device.algorithm.name,
                            "occurredAt" to device.createdAt.toString(),
                            "sourceService" to SOURCE_SERVICE,
                        ),
                    ),
                ),
            )
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // TOCTOU: concurrent enroll for the same credentialId won the DB unique constraint race.
            if (e.causedByUniqueViolation()) throw CredentialAlreadyEnrolledException(command.credentialId)
            throw e
        }
    }

    override suspend fun revoke(command: RevokeDeviceCommand) {
        when (command.mode) {
            RevocationMode.CUSTOMER_PROOF -> {
                val challengeId = requireNotNull(command.challengeId) {
                    "Revoking a device for a customer needs their approved DEVICE_REVOCATION challenge"
                }
                revokeWithStepUp(command, challengeId)
            }

            RevocationMode.STAFF -> revokeForStaff(command)
        }
    }

    private suspend fun revokeForStaff(command: RevokeDeviceCommand) {
        if (!enrolledDeviceRepository.revokeWithAudit(command.partyId, command.deviceId, command.actorId)) {
            throw DeviceNotEnrolledException(command.deviceId.toString())
        }
    }

    /**
     * The step-up-gated revocation (#19204). The reads here only choose the answer a refused caller
     * gets; the repository decides again on locked rows and spends the challenge with the revocation.
     * The device comes first, so a foreign or unknown one answers 404 whatever the challenge says.
     */
    private suspend fun revokeWithStepUp(command: RevokeDeviceCommand, challengeId: UUID) {
        if (enrolledDeviceRepository.findByPartyId(command.partyId).none { it.id == command.deviceId }) {
            throw DeviceNotEnrolledException(command.deviceId.toString())
        }
        val challenge = approvedRevocationChallenge(command, challengeId)
        val refusal = when (
            enrolledDeviceRepository
                .revokeWithStepUp(command.partyId, command.deviceId, command.actorId, challengeId)
        ) {
            StepUpRevocationOutcome.REVOKED -> {
                metrics.scaChallengeResolved(challenge.method.name, "consumed")
                null
            }

            StepUpRevocationOutcome.ALREADY_REVOKED -> null

            StepUpRevocationOutcome.NOT_FOUND -> DeviceNotEnrolledException(command.deviceId.toString())

            // It changed between the read above and the lock; answer from what it is now.
            StepUpRevocationOutcome.CHALLENGE_REFUSED ->
                revocationRefusal(findChallenge(challengeId), command) ?: ScaChallengeNotApprovedException(challengeId)
        }
        refusal?.let { throw it }
    }

    private suspend fun approvedRevocationChallenge(command: RevokeDeviceCommand, challengeId: UUID): ScaChallenge {
        var challenge = findChallenge(challengeId)
        // As in consume(): promote a signature-verified decision nobody has promoted yet, but only on
        // a challenge that is otherwise the right one.
        val now = OffsetDateTime.now(clock)
        if (challenge.status == ScaStatus.PENDING &&
            challenge.deviceRevocationRefusal(command.partyId, command.deviceId, now) ==
            DeviceRevocationRefusal.NOT_APPROVED
        ) {
            challenge = verifyDecoupled(challenge, now)
        }
        revocationRefusal(challenge, command)?.let { throw it }
        return challenge
    }

    private suspend fun findChallenge(challengeId: UUID): ScaChallenge =
        repository.findById(challengeId) ?: throw ScaChallengeNotFoundException(challengeId)

    private fun revocationRefusal(challenge: ScaChallenge, command: RevokeDeviceCommand): RuntimeException? =
        when (challenge.deviceRevocationRefusal(command.partyId, command.deviceId, OffsetDateTime.now(clock))) {
            null -> null

            // Another party's challenge is answered exactly like one that does not exist.
            DeviceRevocationRefusal.OTHER_PARTY -> ScaChallengeNotFoundException(challenge.id)

            DeviceRevocationRefusal.NOT_LINKED -> ScaDynamicLinkingMismatchException(challenge.id)

            DeviceRevocationRefusal.CONSUMED -> ScaChallengeAlreadyConsumedException(challenge.id)

            DeviceRevocationRefusal.EXPIRED -> ScaChallengeExpiredException(challenge.id)

            DeviceRevocationRefusal.NOT_APPROVED -> ScaChallengeNotApprovedException(challenge.id, challenge.status)
        }

    override suspend fun listDevices(query: ListDevicesQuery): List<EnrolledDevice> =
        enrolledDeviceRepository.findByPartyId(query.partyId)

    override suspend fun recordDecision(command: RecordDeviceDecisionCommand): ScaChallenge {
        val now = OffsetDateTime.now(clock)
        val challenge = repository.findById(command.challengeId)
            ?: throw ScaChallengeNotFoundException(command.challengeId)
        if (challenge.isExpired(now)) throw ScaChallengeExpiredException(command.challengeId)
        if (challenge.status != ScaStatus.PENDING) throw ScaChallengeNotAwaitingException(command.challengeId)

        // Fast rejection of an existing decision. The atomic store claim below also handles
        // two valid decisions racing after both callers observe this key as absent.
        if (decisionStore.find(command.challengeId) != null) throw ScaChallengeNotAwaitingException(command.challengeId)

        val device = enrolledDeviceRepository.findByCredentialId(command.credentialId)
            ?: throw DeviceNotEnrolledException(command.credentialId)
        if (device.revokedAt != null) throw DeviceRevokedException(command.credentialId)
        if (device.partyId != challenge.partyId) throw DeviceOwnershipMismatchException(command.credentialId)
        // ADR-0385 D2.3: refused BEFORE the signature is checked or anything is recorded, so the
        // challenge stays PENDING for an older device. A denial from any device is still accepted.
        if (challenge.purpose in AGED_DEVICE_PURPOSES &&
            command.decision == DeviceDecisionType.APPROVED &&
            device.createdAt.isAfter(now.minus(MIN_APPROVING_DEVICE_AGE))
        ) {
            throw DeviceTooRecentlyEnrolledException(command.credentialId)
        }

        // Dynamic linking (RTS Art. 5): the device must have signed THIS challenge's amount+payee.
        val payload = challenge.dynamicLinkingPayload(command.decision)
        val signatureValid = assertionVerifier.verify(
            publicKeySpkiB64 = device.publicKeySpkiB64,
            algorithm = device.algorithm,
            payload = payload,
            signatureB64 = command.signatureB64,
        )
        if (!signatureValid) throw InvalidDeviceAssertionException(command.challengeId)

        val ttl = maxOf(1L, java.time.Duration.between(now, challenge.expiresAt).seconds)
        val recorded = decisionStore.record(
            DeviceApprovalDecision(
                challengeId = command.challengeId,
                credentialId = command.credentialId,
                decision = command.decision,
                signatureB64 = command.signatureB64,
                decidedAt = now,
                decidingPartyId = device.partyId,
                challengeVersion = challenge.version,
            ),
            ttlSeconds = ttl,
        )
        if (!recorded) throw ScaChallengeNotAwaitingException(command.challengeId)
        return challenge
    }

    override suspend fun getChallenge(challengeId: UUID): ScaChallenge =
        repository.findById(challengeId) ?: throw ScaChallengeNotFoundException(challengeId)

    override suspend fun listPendingByParty(partyId: UUID): List<ScaChallenge> =
        repository.findPendingByParty(partyId).filter {
            ReservedNamespace.of(it) !=
                ReservedNamespace.DELEGATION_STATUTORY
        }

    /**
     * Settlement gate (ADR-0021): spend an approved challenge on exactly the operation the
     * device signed. Order matters — every check happens BEFORE the atomic compare-and-consume,
     * so a refused consume never burns the challenge; and the consume happens BEFORE the caller
     * executes the operation, so a replayed request finds the challenge already spent.
     */
    override suspend fun consume(command: ConsumeScaCommand): ScaChallenge {
        val now = OffsetDateTime.now(clock)
        var challenge = repository.findById(command.challengeId)
            ?: throw ScaChallengeNotFoundException(command.challengeId)
        if (challenge.partyId != command.expectedPartyId) {
            throw ScaChallengePartyMismatchException(command.challengeId)
        }
        // ADR-0335 D1: a scoped consumer spends only its own reserved namespace, and nobody else
        // spends that namespace. Checked on the STORED (device-signed) linking data, before anything
        // that could burn the challenge.
        if (!command.scope.permits(challenge)) throw ScaConsumerScopeViolationException(command.challengeId)
        if (challenge.consumedAt != null) return recoverStatutoryReceipt(challenge, command)
        if (challenge.isExpired(now)) throw ScaChallengeExpiredException(command.challengeId)
        // A decoupled challenge may hold a signature-verified device decision that nobody has
        // promoted yet (verify() is a separate call) — resolve it now rather than refusing.
        if (challenge.status == ScaStatus.PENDING &&
            (challenge.method == ScaMethod.PUSH_NOTIFICATION || challenge.method == ScaMethod.BIOMETRIC)
        ) {
            challenge = verifyDecoupled(challenge, now)
        }
        requireApprovedLink(challenge, command)
        if (!repository.markConsumed(command.challengeId)) {
            if (command.scope != STATUTORY_DELEGATION_SCOPE) {
                throw ScaChallengeAlreadyConsumedException(command.challengeId)
            }
            val stored = repository.findById(command.challengeId)
                ?: throw ScaChallengeAlreadyConsumedException(command.challengeId)
            return recoverStatutoryReceipt(stored, command)
        }
        metrics.scaChallengeResolved(challenge.method.name, "consumed")
        if (command.scope == STATUTORY_DELEGATION_SCOPE) {
            val stored = repository.findById(command.challengeId)
                ?: throw ScaChallengeAlreadyConsumedException(command.challengeId)
            return recoverStatutoryReceipt(stored, command)
        }
        return challenge.copy(consumedAt = now)
    }

    private fun recoverStatutoryReceipt(challenge: ScaChallenge, command: ConsumeScaCommand): ScaChallenge {
        if (command.scope != STATUTORY_DELEGATION_SCOPE || challenge.consumedAt == null) {
            throw ScaChallengeAlreadyConsumedException(command.challengeId)
        }
        if (challenge.partyId != command.expectedPartyId || !command.scope.permits(challenge)) {
            throw ScaConsumerScopeViolationException(command.challengeId)
        }
        requireApprovedLink(challenge, command)
        return challenge
    }

    private fun requireApprovedLink(challenge: ScaChallenge, command: ConsumeScaCommand) {
        if (challenge.status != ScaStatus.COMPLETED) {
            throw ScaChallengeNotApprovedException(command.challengeId, challenge.status)
        }
        if (!linkingAuthorises(challenge.dynamicLinkingData, command, challenge.purpose)) {
            throw ScaDynamicLinkingMismatchException(command.challengeId)
        }
        if (command.scope == STATUTORY_DELEGATION_SCOPE) requireStatutoryDevice(challenge, command)
    }

    private fun requireStatutoryDevice(challenge: ScaChallenge, command: ConsumeScaCommand) {
        val statutoryPrincipal = command.statutoryPrincipalPartyId
        val correctCompany = statutoryPrincipal != null && challenge.onBehalfOfPartyId == statutoryPrincipal
        val deviceDecision = challenge.method == ScaMethod.PUSH_NOTIFICATION || challenge.method == ScaMethod.BIOMETRIC
        if (!correctCompany || !deviceDecision || challenge.decidedByPartyId != command.expectedPartyId) {
            throw ScaDynamicLinkingMismatchException(command.challengeId)
        }
    }

    /**
     * A challenge that signed nothing cannot authorise a money movement, a document signature, a
     * card operation OR an approval co-signature; one that signed any of those must match the
     * operation exactly (RTS Art. 5 dynamic linking, extended to documents by ADR-0169 D2, to card
     * management, and to business approvals by #10281).
     */
    private fun linkingAuthorises(
        linking: DynamicLinkingData?,
        command: ConsumeScaCommand,
        purpose: ScaPurpose,
    ): Boolean = (linking ?: DynamicLinkingData.NONE).authorises(
        command.amount,
        command.currency,
        command.creditor,
        command.documentSha256,
        command.ceremonyId,
        command.cardId,
        command.cardAction,
        command.approvalRequestId,
        command.payloadSha256,
        reference = command.reference,
        purpose = purpose,
    )

    private fun buildPushMessage(purpose: ScaPurpose, data: DynamicLinkingData?): String = when (purpose) {
        ScaPurpose.PAYMENT_INITIATION ->
            "Potvrďte platbu ${data?.amount} ${data?.currency} pro ${data?.creditorName}"

        ScaPurpose.APPROVAL ->
            if (data?.amount != null) {
                "Podepište platbu ${data.amount} ${data.currency} pro ${data.creditorName ?: data.creditorIban}"
            } else {
                "Podepište firemní požadavek ke schválení"
            }

        else -> checkNotNull(STATIC_PUSH_MESSAGES[purpose]) { "no push message for $purpose" }
    }

    /** Before any arithmetic, and for every purpose: no longer amount can be stored either. */
    private fun requireBoundedAmount(command: InitiateScaCommand) {
        val length = command.dynamicLinkingData?.amount?.length ?: return
        require(length <= MAX_AMOUNT_LENGTH) { "amount must be at most $MAX_AMOUNT_LENGTH characters" }
    }

    /**
     * A challenge carries only fields its purpose signs: approvalRequestId and payloadSha256 belong
     * to [REQUEST_LINKED_PURPOSES].
     *
     * One exception: a CONSENT_GRANT may repeat its `reference` as approvalRequestId, because its
     * signature covers the reference, or for psd2-service the id itself ([requirePsd2InitiateScope]).
     */
    private fun requireSignedRequestLinking(command: InitiateScaCommand) {
        if (command.purpose in REQUEST_LINKED_PURPOSES) return
        val dl = command.dynamicLinkingData ?: return
        val id = dl.approvalRequestId
        val signedAsReference = command.purpose == ScaPurpose.CONSENT_GRANT && id == dl.reference
        require(dl.payloadSha256 == null && (id == null || signedAsReference)) {
            "approvalRequestId and payloadSha256 are not signed by a ${command.purpose} challenge"
        }
    }

    /**
     * An APPROVAL challenge that is not bound to an approval request and its frozen payload would
     * be a bare "I signed something" — exactly what dynamic linking exists to prevent. Refused at
     * initiate (400), before a challenge exists, rather than at consume.
     */
    private fun requireApprovalLinking(command: InitiateScaCommand) {
        if (command.purpose != ScaPurpose.APPROVAL) return
        val approvalRequestId = command.dynamicLinkingData?.approvalRequestId
        val payloadSha256 = command.dynamicLinkingData?.payloadSha256
        require(!approvalRequestId.isNullOrBlank() && payloadSha256 != null) {
            "APPROVAL challenge requires dynamicLinkingData.approvalRequestId and payloadSha256"
        }
        require(SHA256_HEX.matches(payloadSha256)) { "payloadSha256 must be 64 hex characters" }
        require(approvalRequestId.length <= MAX_APPROVAL_REQUEST_ID) {
            "approvalRequestId must be at most $MAX_APPROVAL_REQUEST_ID characters"
        }
        // A payment approval signs amount, currency and creditor in canonical form (see
        // approvalLinkingPayload): all three or none, and an amount that has a canonical form.
        val dl = requireNotNull(command.dynamicLinkingData)
        // The canonical form of an approval has no document or card segment.
        require(listOfNotNull(dl.documentSha256, dl.ceremonyId, dl.cardId, dl.cardAction).isEmpty()) {
            "APPROVAL challenge carries no document or card linking"
        }
        if (dl.amount != null || dl.currency != null || dl.creditorIban != null) {
            require(dl.amount != null && !dl.currency.isNullOrBlank() && !dl.creditorIban.isNullOrBlank()) {
                "a payment APPROVAL challenge needs amount, currency and creditorIban together"
            }
            require(runCatching { canonicalAmount(dl.amount) }.isSuccess) {
                "amount must be a decimal with at most $MAX_AMOUNT_INTEGER_DIGITS integer and two fractional digits"
            }
        }
    }

    /**
     * The MCP_CONNECT consumer (ADR-0385 D3) is the one scoped consumer OPA admits to initiate, so it
     * raises only challenges it could itself spend: MCP_CLIENT_CONNECT, signed into `mcp-connect:`.
     * It therefore cannot raise a payment or approval prompt on a customer's device. Other scoped
     * consumers (pension) hold no initiate grant at all; OPA refuses them before this point.
     */
    private fun requireInitiateScope(command: InitiateScaCommand) {
        // And the converse: a connect prompt is raised by the authorization server's consumer ONLY.
        // Any other OPA-admitted initiator (the edge holds scaChallenge.initiate) is refused, so no
        // caller but Keycloak can push "connect an assistant" to a customer's device.
        if (command.purpose == ScaPurpose.MCP_CLIENT_CONNECT &&
            command.scope != ConsumerScope.Reserved(ReservedNamespace.MCP_CONNECT)
        ) {
            throw ScaInitiateScopeViolationException(command.purpose)
        }
        requirePsd2InitiateScope(command)
        val scope = command.scope as? ConsumerScope.Reserved ?: return
        if (scope.namespace != ReservedNamespace.MCP_CONNECT) return
        val id = command.dynamicLinkingData?.approvalRequestId
        if (command.purpose !in scope.namespace.purposes || id == null || !scope.namespace.isWellFormed(id)) {
            throw ScaInitiateScopeViolationException(command.purpose)
        }
    }

    /**
     * #15016: psd2-service raises only challenges of its own namespace, and nobody else raises one.
     * The operation in the id must match the purpose, and a consent challenge must repeat the id as
     * `reference`, so the two fields can never name different consents, and carry nothing else.
     */
    private fun requirePsd2InitiateScope(command: InitiateScaCommand) {
        val dl = command.dynamicLinkingData
        val id = dl?.approvalRequestId
        val inNamespace = id?.startsWith(ReservedNamespace.PSD2.prefix) == true
        val isPsd2 = command.scope == ConsumerScope.Reserved(ReservedNamespace.PSD2)
        if (!isPsd2 && !inNamespace) return
        val matches = isPsd2 &&
            id != null &&
            ReservedNamespace.PSD2.isWellFormed(id) &&
            when (command.purpose) {
                ScaPurpose.CONSENT_GRANT ->
                    id.startsWith("psd2-consent:") &&
                        dl == DynamicLinkingData(null, null, null, null, reference = id, approvalRequestId = id)
                ScaPurpose.APPROVAL -> id.startsWith("psd2-payment:") && dl.amount != null
                else -> false
            }
        if (!matches) throw ScaInitiateScopeViolationException(command.purpose)
    }

    /**
     * ADR-0385 D3: an MCP_CLIENT_CONNECT challenge must be bound to ONE authorization request — its
     * PAR request id in the reserved `mcp-connect:` namespace — and to the SHA-256 of that request's
     * canonical context, or an approval for one connect could release another. It signs no payment,
     * document or card, so those fields are refused rather than silently carried.
     */
    private fun requireMcpConnectLinking(command: InitiateScaCommand) {
        val dl = command.dynamicLinkingData
        if (command.purpose != ScaPurpose.MCP_CLIENT_CONNECT) {
            // No other purpose may sign itself into the connect namespace: a challenge spendable by
            // nobody today would become spendable by the authorization server the day it is declared.
            require(dl?.approvalRequestId?.startsWith(ReservedNamespace.MCP_CONNECT.prefix) != true) {
                "approvalRequestId prefix ${ReservedNamespace.MCP_CONNECT.prefix} is reserved to MCP_CLIENT_CONNECT"
            }
            return
        }
        val approvalRequestId = dl?.approvalRequestId
        val payloadSha256 = dl?.payloadSha256
        require(!approvalRequestId.isNullOrBlank() && payloadSha256 != null) {
            "MCP_CLIENT_CONNECT challenge requires dynamicLinkingData.approvalRequestId and payloadSha256"
        }
        require(SHA256_HEX.matches(payloadSha256)) { "payloadSha256 must be 64 hex characters" }
        require(ReservedNamespace.MCP_CONNECT.isWellFormed(approvalRequestId)) {
            "MCP_CLIENT_CONNECT approvalRequestId must be ${ReservedNamespace.MCP_CONNECT.prefix}<request id>"
        }
        require(
            dl.amount == null &&
                dl.currency == null &&
                dl.creditorIban == null &&
                dl.documentSha256 == null &&
                dl.ceremonyId == null &&
                dl.cardId == null &&
                dl.cardAction == null,
        ) { "MCP_CLIENT_CONNECT challenge carries no payment, document or card linking" }
    }

    /**
     * A DEVICE_REVOCATION challenge names exactly one device and nothing else, and no other purpose
     * may name one: its canonical form would not sign the field, so accepting it would promise a
     * binding the device never made.
     */
    private fun requireDeviceRevocationLinking(command: InitiateScaCommand) {
        val dl = command.dynamicLinkingData
        if (command.purpose != ScaPurpose.DEVICE_REVOCATION) {
            require(dl?.deviceId == null) { "dynamicLinkingData.deviceId is reserved to DEVICE_REVOCATION" }
            return
        }
        val deviceId = requireNotNull(dl?.deviceId) {
            "DEVICE_REVOCATION challenge requires dynamicLinkingData.deviceId"
        }
        require(dl == DynamicLinkingData(null, null, null, null, null, deviceId = deviceId)) {
            "DEVICE_REVOCATION challenge carries no linking data but deviceId"
        }
    }

    private fun buildIdempotencyKey(command: InitiateScaCommand, method: ScaMethod): String {
        val dl = command.dynamicLinkingData
        val base = listOf(
            command.partyId,
            command.purpose,
            method,
            dl?.amount,
            dl?.currency,
            dl?.creditorIban,
            dl?.creditorName,
            dl?.reference,
            command.redirectUrl,
        )
        // A CARD_MANAGEMENT challenge carries none of the payment fields above, so without the
        // card binding every card challenge for a party would collapse to the SAME key: raising
        // card A's limit would replay the still-PENDING challenge signed for card B's PAN reveal.
        // Appended only when present, so payment/document/login keys keep the exact string they
        // already hash to (a key change would silently drop dedupe across a rolling deploy).
        val cardSegments = if (dl?.cardId != null || dl?.cardAction != null) {
            listOf(dl.cardId, dl.cardAction)
        } else {
            emptyList()
        }
        // Same rule for an APPROVAL and an MCP_CLIENT_CONNECT (ADR-0385 D3: two concurrent connect
        // flows must get two challenges): challenges for different approval requests (or for an edited
        // payload) must never collapse to one replayed challenge.
        val approvalSegments = if (dl?.approvalRequestId != null || dl?.payloadSha256 != null) {
            listOf(dl.approvalRequestId, dl.payloadSha256?.lowercase())
        } else {
            emptyList()
        }
        // And for a device revocation: the approval for device A must not be replayed for device B.
        val deviceSegments = listOfNotNull(dl?.deviceId)
        return (base + cardSegments + approvalSegments + deviceSegments).joinToString(":") { it?.toString() ?: "-" }
    }
}

private val STATUTORY_DELEGATION_SCOPE = ConsumerScope.Reserved(ReservedNamespace.DELEGATION_STATUTORY)

/**
 * An idempotent challenge may be replayed only while it is still actionable: still PENDING,
 * not yet consumed, and not expired. A challenge that already carries a (write-once) device
 * decision is additionally excluded by the caller via the decision store.
 */
private fun ScaChallenge.isReplayable(now: OffsetDateTime): Boolean =
    status == ScaStatus.PENDING && consumedAt == null && !isExpired(now)

/**
 * The `openbank.sca.events` discriminator. Declared once so the outbox column and the payload
 * body cannot drift apart again — they are read by different consumers and only the body
 * reaches onboarding-service.
 */
private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")

private const val DEVICE_ENROLLED_EVENT_TYPE = "DEVICE_ENROLLED"

/**
 * Producing service, read by `AuditConsumer.resolveSourceService` as the strongest
 * (EVENT-sourced) attribution — issue #3994/#5256. `eventType` ("DEVICE_ENROLLED") is unchanged
 * (load-bearing for onboarding-service's `OnboardingEventConsumer`, and customer-edge already
 * writes its own distinct "SCA_DEVICE_ENROLLED" eventType for a different event on a different
 * topic, so there is no fleet-wide collision to worry about). `sourceService` has no consumer
 * today, so it is safe to add net-new. Value matches the fleet's audit convention: the module
 * directory without the `openbank-` prefix — audit-service does not currently subscribe to
 * `openbank.sca.events` at all (absent from both `TopicAttribution` and its consumed-topics
 * list), so this field is forward-looking rather than fixing a live "unknown" row today.
 */
private const val SOURCE_SERVICE = "sca-service"

private fun Throwable.causedByUniqueViolation(): Boolean {
    var t: Throwable? = this
    while (t != null) {
        if (t.message?.contains("23505") == true) return true
        t = t.cause
    }
    return false
}

/** Purposes whose push text carries no dynamic-linking data. */
internal val STATIC_PUSH_MESSAGES: Map<ScaPurpose, String> = mapOf(
    ScaPurpose.CONSENT_GRANT to "Potvrďte udělení přístupu k vašemu účtu",
    ScaPurpose.LOGIN to "Potvrďte přihlášení do OpenBank",
    ScaPurpose.AGENT_ACTION to "Potvrďte akci bankovního agenta",
    ScaPurpose.SENSITIVE_DATA_ACCESS to "Potvrďte přístup k citlivým údajům",
    ScaPurpose.DOCUMENT_SIGNING to "Potvrďte podpis dokumentu",
    ScaPurpose.CARD_MANAGEMENT to "Potvrďte operaci s platební kartou",
    ScaPurpose.DELEGATION_GRANT to "Potvrďte sdílení přístupu k vašemu produktu",
    ScaPurpose.DELEGATION_ACCEPT to "Potvrďte přijetí sdíleného přístupu",
    ScaPurpose.DELEGATION_APPROVAL_GROUP to "Potvrďte změnu skupiny schvalovatelů",
    ScaPurpose.SAVINGS_WITHDRAW_APPROVAL to "Potvrďte výběr ze spořicího cíle",
    // Neutral on purpose (ADR-0385 D3): the app renders the connect screen only from the
    // device-signed context, never from push text.
    ScaPurpose.MCP_CLIENT_CONNECT to "Potvrďte připojení aplikace k vašemu účtu",
    ScaPurpose.DEVICE_REVOCATION to "Potvrďte odebrání zařízení pro schvalování",
)
