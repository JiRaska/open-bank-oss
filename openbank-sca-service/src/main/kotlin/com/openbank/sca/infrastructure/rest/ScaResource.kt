// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.api.error.ApiError
import com.openbank.libs.api.error.ErrorCode
import com.openbank.libs.audit.AuditChannel
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditResult
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.idempotency.IdempotencyRequestInProgressException
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.libs.idempotency.ReserveResult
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
import com.openbank.sca.application.usecase.CredentialAlreadyEnrolledException
import com.openbank.sca.application.usecase.DeviceNotEnrolledException
import com.openbank.sca.application.usecase.DeviceOwnershipMismatchException
import com.openbank.sca.application.usecase.DeviceRevokedException
import com.openbank.sca.application.usecase.DeviceTooRecentlyEnrolledException
import com.openbank.sca.application.usecase.InvalidDeviceAssertionException
import com.openbank.sca.application.usecase.NonNaturalPersonEnrolmentException
import com.openbank.sca.application.usecase.PartyRegisterUnavailableException
import com.openbank.sca.application.usecase.ScaChallengeAlreadyConsumedException
import com.openbank.sca.application.usecase.ScaChallengeExpiredException
import com.openbank.sca.application.usecase.ScaChallengeMaxAttemptsException
import com.openbank.sca.application.usecase.ScaChallengeNotApprovedException
import com.openbank.sca.application.usecase.ScaChallengeNotAwaitingException
import com.openbank.sca.application.usecase.ScaChallengeNotFoundException
import com.openbank.sca.application.usecase.ScaChallengePartyMismatchException
import com.openbank.sca.application.usecase.ScaConsumerScopeViolationException
import com.openbank.sca.application.usecase.ScaDynamicLinkingMismatchException
import com.openbank.sca.application.usecase.ScaInitiateScopeViolationException
import com.openbank.sca.application.usecase.ScaMethodNotDeliverableException
import com.openbank.sca.application.usecase.ScaVerificationFailedException
import com.openbank.sca.domain.model.DeviceDecisionType
import com.openbank.sca.domain.model.DynamicLinkingData
import com.openbank.sca.domain.model.EnrolledDevice
import com.openbank.sca.domain.model.ScaChallenge
import com.openbank.sca.domain.model.ScaMethod
import com.openbank.sca.domain.model.ScaPurpose
import com.openbank.sca.domain.model.ScaStatus
import com.openbank.sca.domain.model.SignatureAlgorithm
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

data class InitiateScaRequest(
    val partyId: UUID,
    val purpose: ScaPurpose,
    val preferredMethod: ScaMethod?,
    val dynamicLinkingData: DynamicLinkingData?,
    val redirectUrl: String?,
    /** The entity the human acts for (`X-Acting-For` at the edge). Context only (#10281 item 3). */
    val onBehalfOfPartyId: UUID? = null,
)

data class VerifyScaRequest(val partyId: UUID, val otp: String?)

data class EnrollDeviceRequest(
    val credentialId: String,
    /** Base64 X.509 SubjectPublicKeyInfo of the device public key. */
    val publicKey: String,
    val algorithm: SignatureAlgorithm,
)

data class EnrolledDeviceResponse(
    val id: UUID,
    val partyId: UUID,
    val credentialId: String,
    val algorithm: SignatureAlgorithm,
    val enrolledAt: String,
    val revokedAt: String? = null,
) {
    companion object {
        fun from(d: EnrolledDevice) = EnrolledDeviceResponse(
            d.id,
            d.partyId,
            d.credentialId,
            d.algorithm,
            d.createdAt.toString(),
            d.revokedAt?.toString(),
        )
    }
}

data class RecordDecisionRequest(
    val credentialId: String,
    val decision: DeviceDecisionType,
    /** Base64 signature over the challenge's dynamic-linking payload. */
    val signature: String,
)

data class ScaChallengeResponse(
    val id: UUID,
    val partyId: UUID,
    val purpose: ScaPurpose,
    val method: ScaMethod,
    val status: ScaStatus,
    val expiresAt: String,
    val completedAt: String?,
    val consumedAt: String?,
    val attemptCount: Int,
    val maxAttempts: Int,
    /** The entity the human acted for, when the challenge was raised under `X-Acting-For`. */
    val onBehalfOfPartyId: UUID? = null,
    /** Whose enrolled device decided this challenge (#10281 item 3); null while undecided. */
    val decidedByPartyId: UUID? = null,
    /** The business object the signature covers, so a reader can tell WHICH one was approved (#15016). */
    val approvalRequestId: String? = null,
    /** What the device signed about a payment or a request; null when the challenge links nothing. */
    val linking: SignedLinkingResponse? = null,
) {
    companion object {
        fun from(c: ScaChallenge) = ScaChallengeResponse(
            id = c.id,
            partyId = c.partyId,
            purpose = c.purpose,
            method = c.method,
            status = c.status,
            expiresAt = c.expiresAt.toString(),
            completedAt = c.completedAt?.toString(),
            consumedAt = c.consumedAt?.toString(),
            attemptCount = c.attemptCount,
            maxAttempts = c.maxAttempts,
            onBehalfOfPartyId = c.onBehalfOfPartyId,
            decidedByPartyId = c.decidedByPartyId,
            approvalRequestId = c.dynamicLinkingData?.approvalRequestId,
            linking = c.dynamicLinkingData?.let {
                SignedLinkingResponse(it.amount, it.currency, it.creditorIban, it.approvalRequestId, it.payloadSha256)
            },
        )
    }
}

/** A service that relies on a consumed challenge compares these with its own instruction. */
data class SignedLinkingResponse(
    val amount: String?,
    val currency: String?,
    val creditorIban: String?,
    val approvalRequestId: String?,
    val payloadSha256: String?,
)

/**
 * A pending SCA challenge projected for the app's approval list (#8): the dynamic-linking data
 * (amount, creditor) is surfaced so the customer sees WHAT they are approving before signing.
 */
data class PendingScaResponse(
    val id: UUID,
    val purpose: ScaPurpose,
    val method: ScaMethod,
    val amount: String?,
    val currency: String?,
    val creditorIban: String?,
    val creditorName: String?,
    val reference: String?,
    val expiresAt: String,
    val createdAt: String,
    /** For an APPROVAL challenge: the approval request being co-signed. */
    val approvalRequestId: String? = null,
    /** For an APPROVAL challenge: SHA-256 of the frozen payload the signer is shown. */
    val payloadSha256: String? = null,
    val onBehalfOfPartyId: UUID? = null,
    /** For a DEVICE_REVOCATION challenge: the device the signer is shown and revokes. */
    val deviceId: UUID? = null,
) {
    companion object {
        fun from(c: ScaChallenge) = PendingScaResponse(
            id = c.id,
            purpose = c.purpose,
            method = c.method,
            amount = c.dynamicLinkingData?.amount,
            currency = c.dynamicLinkingData?.currency,
            creditorIban = c.dynamicLinkingData?.creditorIban,
            creditorName = c.dynamicLinkingData?.creditorName,
            reference = c.dynamicLinkingData?.reference,
            expiresAt = c.expiresAt.toString(),
            createdAt = c.createdAt.toString(),
            approvalRequestId = c.dynamicLinkingData?.approvalRequestId,
            payloadSha256 = c.dynamicLinkingData?.payloadSha256,
            onBehalfOfPartyId = c.onBehalfOfPartyId,
            deviceId = c.dynamicLinkingData?.deviceId,
        )
    }
}

/**
 * Compare-and-consume body (settlement gate): the caller states the operation it is about
 * to execute; the challenge is spent only when the device-signed dynamic-linking data
 * authorises exactly that operation. `creditor` is the creditor IBAN (SEPA) or the Czech
 * "number/bankcode" account (domestic) — whatever the device displayed and signed.
 */
data class ConsumeScaRequest(
    val partyId: UUID,
    val amount: String? = null,
    val currency: String? = null,
    val creditor: String? = null,
    /** Opaque operation fingerprint displayed and signed by the approving device. */
    val reference: String? = null,
    /** Document content address (SHA-256), for a DOCUMENT_SIGNING challenge (ADR-0169 D2). */
    val documentSha256: String? = null,
    /** The signature ceremony this consume is scoped to, for a DOCUMENT_SIGNING challenge. */
    val ceremonyId: String? = null,
    /** The card this consume is scoped to, for a CARD_MANAGEMENT challenge. */
    val cardId: String? = null,
    /** The card operation being executed (`LIMIT_INCREASE`, `REVEAL_DETAILS`, ...), for a CARD_MANAGEMENT challenge. */
    val cardAction: String? = null,
    /** The approval request this consume is scoped to, for an APPROVAL challenge (#10281). */
    val approvalRequestId: String? = null,
    /** SHA-256 of the frozen payload being released or co-signed, for an APPROVAL challenge. */
    val payloadSha256: String? = null,
)

@Path("/api/v1/sca")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Suppress("LongParameterList") // one use-case port per operation (hexagonal), wired by Arc
class ScaResource(
    private val initiateSca: InitiateScaUseCase,
    private val verifySca: VerifyScaUseCase,
    private val getSca: GetScaUseCase,
    private val enrollDevice: EnrollDeviceUseCase,
    private val listDevices: ListDevicesUseCase,
    private val revokeDevice: RevokeDeviceUseCase,
    private val recordDecision: RecordDeviceDecisionUseCase,
    private val consumeSca: ConsumeScaUseCase,
    private val idempotencyStore: IdempotencyStore,
    private val objectMapper: ObjectMapper,
) {
    // SecurityIdentity carries the authenticated principal across coroutine dispatch
    // (smallrye-context-propagation). Used for ownership enforcement on device enrollment.
    @Inject
    lateinit var identity: SecurityIdentity

    @Inject
    lateinit var auditPublisher: AuditEventPublisher

    @POST
    @Path("/challenges")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "scaChallenge.initiate")
    suspend fun initiate(
        request: InitiateScaRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam("X-Request-ID") xRequestId: String?,
    ): Response {
        val requestKey = idempotencyKey?.takeIf { it.isNotBlank() } ?: xRequestId?.takeIf { it.isNotBlank() }
        val command = InitiateScaCommand(
            partyId = request.partyId,
            purpose = request.purpose,
            preferredMethod = request.preferredMethod,
            dynamicLinkingData = request.dynamicLinkingData,
            redirectUrl = request.redirectUrl,
            onBehalfOfPartyId = request.onBehalfOfPartyId,
            scope = ConsumerScopes.forPrincipal(ServiceAccountIdentity.verifiedPrincipalName(identity)),
        )
        if (requestKey == null) {
            return Response.status(201).entity(ScaChallengeResponse.from(initiateSca.initiate(command))).build()
        }
        // #10916: the key is bound to the request it was first used for, and claimed atomically
        // BEFORE any challenge is minted — a concurrent duplicate sees InFlight, a different body
        // sees Mismatch, and neither mints anything.
        val storeKey = scaCreateKey(request.partyId, requestKey)
        val requestHash = RequestFingerprints.of(objectMapper, "POST", CHALLENGES_PATH, request)
        when (val reservation = idempotencyStore.reserve(storeKey, requestHash)) {
            is ReserveResult.Replay -> return Response.status(reservation.record.statusCode)
                .entity(reservation.record.responseBody)
                .type(MediaType.APPLICATION_JSON)
                .header("X-Idempotency-Replayed", "true")
                .build()

            ReserveResult.Mismatch -> throw IdempotencyKeyReusedException()

            ReserveResult.InFlight -> throw IdempotencyRequestInProgressException()

            ReserveResult.Reserved -> Unit
        }
        // Any failure (including cancellation) drops the marker so a retry of the same request
        // can run instead of reading InFlight until the marker's TTL lapses.
        var completed = false
        val responseBody = try {
            ScaChallengeResponse.from(initiateSca.initiate(command)).also { completed = true }
        } finally {
            if (!completed) withContext(NonCancellable) { idempotencyStore.release(storeKey, requestHash) }
        }
        idempotencyStore.save(
            storeKey,
            requestHash = requestHash,
            statusCode = 201,
            responseBody = objectMapper.writeValueAsString(responseBody),
            ttlSeconds = 300,
        )
        return Response.status(201).entity(responseBody).build()
    }

    @POST
    @Path("/challenges/{id}/verify")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "scaChallenge.verify", resource = "#id")
    suspend fun verify(@PathParam("id") id: UUID, request: VerifyScaRequest): ScaChallengeResponse {
        val challenge = verifySca.verify(VerifyScaCommand(id, request.partyId, request.otp))
        return ScaChallengeResponse.from(challenge)
    }

    @GET
    @Path("/challenges/{id}")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "scaChallenge.read", resource = "#id")
    suspend fun get(@PathParam("id") id: UUID): ScaChallengeResponse =
        ScaChallengeResponse.from(getSca.getChallenge(id))

    /**
     * Live challenges awaiting a decision for a party — the "pending approvals" list behind the
     * decoupled/push SCA flow (#8). Unlike [get] this projects the dynamic-linking data (amount,
     * creditor) so the app can render WHAT is being approved. ROLE_CUSTOMER is allowed because the
     * edge forwards the caller's own partyId (same stance as [listDevices]).
     */
    @GET
    @Path("/parties/{partyId}/challenges/pending")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_CUSTOMER")
    @Authorize(action = "scaChallenge.read", resource = "#partyId")
    suspend fun listPending(@PathParam("partyId") partyId: UUID): List<PendingScaResponse> {
        identity.requirePartyOwnership(partyId)
        return getSca.listPendingByParty(partyId).map { PendingScaResponse.from(it) }
    }

    /**
     * List device credentials enrolled to a party (ADR-0021, ADR-0068 onboarding cockpit).
     * Includes ROLE_CUSTOMER (unlike the other endpoints here) because this one carries its
     * own ownership check below — a customer-realm caller can only ever list their own devices.
     */
    @GET
    @Path("/parties/{partyId}/devices")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_CUSTOMER")
    @Authorize(action = "device.list", resource = "#partyId")
    suspend fun listDevices(@PathParam("partyId") partyId: UUID): List<EnrolledDeviceResponse> {
        identity.requirePartyOwnership(partyId)
        return listDevices.listDevices(ListDevicesQuery(partyId)).map { EnrolledDeviceResponse.from(it) }
    }

    /**
     * Enrol a device credential to a party (ADR-0021). Includes ROLE_CUSTOMER for the same
     * reason as [listDevices] — the ownership check below is the real gate for a customer
     * caller.
     */
    @POST
    @Path("/parties/{partyId}/devices")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_CUSTOMER")
    @Authorize(action = "device.enroll", resource = "#partyId")
    suspend fun enroll(@PathParam("partyId") partyId: UUID, request: EnrollDeviceRequest): Response {
        identity.requirePartyOwnership(partyId)
        val device = enrollDevice.enroll(
            EnrollDeviceCommand(
                partyId = partyId,
                credentialId = request.credentialId,
                publicKeySpkiB64 = request.publicKey,
                algorithm = request.algorithm,
            ),
        )
        return Response.status(201).entity(EnrolledDeviceResponse.from(device)).build()
    }

    /**
     * Revoke a device credential. Two callers exist, told apart by verified token claims ([revocationMode]):
     * staff, for whom the challenge header is not read, and the customer edge acting for a customer,
     * which must present that customer's approved DEVICE_REVOCATION challenge for exactly this device
     * (#19204). It is spent in the revocation's transaction, and the DEVICE_REVOKED outbox event
     * committed with it records the challenge and the approving credential.
     */
    @DELETE
    @Path("/parties/{partyId}/devices/{deviceId}")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "device.revoke", resource = "#partyId")
    suspend fun revoke(
        @PathParam("partyId") partyId: UUID,
        @PathParam("deviceId") deviceId: UUID,
        @HeaderParam(SCA_CHALLENGE_HEADER) scaChallengeId: String?,
    ): Response {
        val mode = identity.revocationMode()
        val challengeId = when (mode) {
            RevocationMode.STAFF -> null
            RevocationMode.CUSTOMER_PROOF -> requiredChallengeId(scaChallengeId)
        }
        revokeDevice.revoke(RevokeDeviceCommand(partyId, deviceId, identity.principal.name, mode, challengeId))
        return Response.noContent().build()
    }

    /**
     * Record an out-of-band approval/denial from the enrolled device. Authenticated as the
     * device/party (a different principal from the verify caller). Includes ROLE_CUSTOMER: the
     * real security boundary here is the signature check inside [recordDecision] (verified
     * against the challenge's dynamic-linking data), not caller identity — an attacker can't
     * forge a decision without the enrolled device's private key even with a valid ROLE_CUSTOMER
     * token for a different party.
     */
    @POST
    @Path("/challenges/{id}/decision")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_CUSTOMER")
    @Authorize(action = "scaChallenge.decide", resource = "#id")
    suspend fun decide(@PathParam("id") id: UUID, request: RecordDecisionRequest): ScaChallengeResponse {
        val challenge = recordDecision.recordDecision(
            RecordDeviceDecisionCommand(
                challengeId = id,
                credentialId = request.credentialId,
                decision = request.decision,
                signatureB64 = request.signature,
            ),
        )
        return ScaChallengeResponse.from(challenge)
    }

    /**
     * Spend an approved challenge on the operation it authorised (ADR-0021 settlement gate;
     * single-use per RTS Art. 5). Called by the customer edge — an M2M, operator-realm
     * principal — immediately BEFORE forwarding a payment to the money path, so a payment can
     * only ever execute behind a device-signed, amount+payee-bound, unconsumed approval.
     *
     * The same endpoint gates document signing (`documentSha256`+`ceremonyId`) and card
     * management (`cardId`+`cardAction`): the caller states the operation it is about to execute
     * in whichever shape applies, and EVERY linking field is compared, so a challenge raised for
     * one shape can never be spent on another (a payment challenge consumed with a `cardId`, or a
     * card challenge consumed with an `amount`, both 409).
     */
    @POST
    @Path("/challenges/{id}/consume")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_API", "ROLE_ADMIN")
    @Authorize(action = "scaChallenge.consume", resource = "#id")
    suspend fun consume(@PathParam("id") id: UUID, request: ConsumeScaRequest): ScaChallengeResponse {
        val consumer = identity.principal?.name
        val command = ConsumeScaCommand(
            challengeId = id,
            expectedPartyId = request.partyId,
            amount = request.amount,
            currency = request.currency,
            creditor = request.creditor,
            reference = request.reference,
            documentSha256 = request.documentSha256,
            ceremonyId = request.ceremonyId,
            cardId = request.cardId,
            cardAction = request.cardAction,
            approvalRequestId = request.approvalRequestId,
            payloadSha256 = request.payloadSha256,
            // The reservation follows the VERIFIED service-account identity (azp bound to
            // preferred_username), never the display name a person's token could also carry.
            scope = ConsumerScopes.forPrincipal(ServiceAccountIdentity.verifiedPrincipalName(identity)),
        )
        val challenge = try {
            consumeSca.consume(command)
        } catch (e: ScaConsumerScopeViolationException) {
            auditPublisher.auditConsume(consumer, request.partyId, id, AuditResult.DENIED)
            throw e
        }
        auditPublisher.auditConsume(consumer, request.partyId, id, AuditResult.SUCCESS)
        return ScaChallengeResponse.from(challenge)
    }

    private fun scaCreateKey(partyId: UUID, requestKey: String) = "sca:initiate:$partyId:$requestKey"

    private companion object {
        const val CHALLENGES_PATH = "/api/v1/sca/challenges"
    }
}

private const val SCA_CHALLENGE_HEADER = "X-SCA-Challenge-Id"

private fun requiredChallengeId(header: String?): UUID {
    requireNotNull(header) {
        "$SCA_CHALLENGE_HEADER header is required: revoking a device for a customer needs their approval"
    }
    return requireNotNull(runCatching { UUID.fromString(header) }.getOrNull()) {
        "$SCA_CHALLENGE_HEADER header must be a UUID"
    }
}

private fun err(code: ErrorCode, msg: String) = ApiError(
    traceId = Ids.randomId().toString(),
    status = code.httpStatus,
    code = code.code,
    message = msg,
    timestamp = Instant.now(),
)

@Provider
class ScaNotFoundMapper : ExceptionMapper<ScaChallengeNotFoundException> {
    override fun toResponse(e: ScaChallengeNotFoundException): Response =
        Response.status(404).entity(err(ErrorCode.NOT_FOUND, e.message ?: "Not found")).build()
}

/**
 * 422, not 400: the request is well formed and the method is a valid enum value — this deployment
 * simply cannot deliver it. Same status as an expired challenge, which is also a "valid request,
 * cannot proceed" answer.
 */
private const val UNPROCESSABLE_ENTITY = 422

@Provider
class ScaMethodNotDeliverableMapper : ExceptionMapper<ScaMethodNotDeliverableException> {
    override fun toResponse(e: ScaMethodNotDeliverableException): Response = Response.status(UNPROCESSABLE_ENTITY)
        .entity(err(ErrorCode.VALIDATION_ERROR, e.message ?: "Method not deliverable"))
        .build()
}

@Provider
class ScaExpiredMapper : ExceptionMapper<ScaChallengeExpiredException> {
    override fun toResponse(e: ScaChallengeExpiredException): Response =
        Response.status(422).entity(err(ErrorCode.VALIDATION_ERROR, e.message ?: "Expired")).build()
}

@Provider
class ScaMaxAttemptsMapper : ExceptionMapper<ScaChallengeMaxAttemptsException> {
    override fun toResponse(e: ScaChallengeMaxAttemptsException): Response =
        Response.status(429).entity(err(ErrorCode.VALIDATION_ERROR, e.message ?: "Too many attempts")).build()
}

@Provider
class ScaVerificationFailedMapper : ExceptionMapper<ScaVerificationFailedException> {
    override fun toResponse(e: ScaVerificationFailedException): Response =
        Response.status(401).entity(err(ErrorCode.UNAUTHORIZED, e.message ?: "Verification failed")).build()
}

@Provider
class ScaNotAwaitingMapper : ExceptionMapper<ScaChallengeNotAwaitingException> {
    override fun toResponse(e: ScaChallengeNotAwaitingException): Response =
        Response.status(409).entity(err(ErrorCode.VALIDATION_ERROR, e.message ?: "Not awaiting decision")).build()
}

@Provider
class DeviceNotEnrolledMapper : ExceptionMapper<DeviceNotEnrolledException> {
    override fun toResponse(e: DeviceNotEnrolledException): Response =
        Response.status(404).entity(err(ErrorCode.NOT_FOUND, e.message ?: "Device not enrolled")).build()
}

// Handles both the pre-check conflict and the TOCTOU unique-constraint race (23505 → 409 Conflict).
@Provider
class DeviceCredentialConflictMapper : ExceptionMapper<CredentialAlreadyEnrolledException> {
    override fun toResponse(e: CredentialAlreadyEnrolledException): Response = Response.status(Response.Status.CONFLICT)
        .entity(err(ErrorCode.VALIDATION_ERROR, e.message ?: "Credential conflict")).build()
}

@Provider
class DeviceRevokedMapper : ExceptionMapper<DeviceRevokedException> {
    override fun toResponse(e: DeviceRevokedException): Response =
        Response.status(Response.Status.FORBIDDEN).entity(err(ErrorCode.FORBIDDEN, e.message!!)).build()
}

@Provider
class DeviceOwnershipMismatchMapper : ExceptionMapper<DeviceOwnershipMismatchException> {
    override fun toResponse(e: DeviceOwnershipMismatchException): Response =
        Response.status(403).entity(err(ErrorCode.FORBIDDEN, e.message ?: "Device ownership mismatch")).build()
}

@Provider
class DeviceTooRecentlyEnrolledMapper : ExceptionMapper<DeviceTooRecentlyEnrolledException> {
    override fun toResponse(e: DeviceTooRecentlyEnrolledException): Response =
        Response.status(Response.Status.FORBIDDEN)
            .entity(err(ErrorCode.FORBIDDEN, e.message ?: "Device enrolled too recently")).build()
}

@Provider
class InvalidDeviceAssertionMapper : ExceptionMapper<InvalidDeviceAssertionException> {
    override fun toResponse(e: InvalidDeviceAssertionException): Response =
        Response.status(401).entity(err(ErrorCode.UNAUTHORIZED, e.message ?: "Invalid device assertion")).build()
}

@Provider
class ScaNotApprovedMapper : ExceptionMapper<ScaChallengeNotApprovedException> {
    // ADR-0385 D3: a still-PENDING challenge gets its own code, so a poller (the Keycloak
    // withheld-code authenticator) can tell "wait" from "denied/failed" and from any other 400.
    override fun toResponse(e: ScaChallengeNotApprovedException): Response {
        val body = err(ErrorCode.VALIDATION_ERROR, e.message ?: "Challenge not approved")
        return Response.status(ErrorCode.VALIDATION_ERROR.httpStatus)
            .entity(if (e.status == ScaStatus.PENDING) body.copy(code = SCA_CHALLENGE_PENDING) else body).build()
    }
}

/** The 400 `code` of a consume refused only because the device has not decided yet. */
const val SCA_CHALLENGE_PENDING = "SCA_CHALLENGE_PENDING"

@Provider
class ScaAlreadyConsumedMapper : ExceptionMapper<ScaChallengeAlreadyConsumedException> {
    override fun toResponse(e: ScaChallengeAlreadyConsumedException): Response =
        Response.status(Response.Status.CONFLICT)
            .entity(err(ErrorCode.VALIDATION_ERROR, e.message ?: "Challenge already consumed")).build()
}

@Provider
class ScaPartyMismatchMapper : ExceptionMapper<ScaChallengePartyMismatchException> {
    override fun toResponse(e: ScaChallengePartyMismatchException): Response =
        Response.status(Response.Status.FORBIDDEN)
            .entity(err(ErrorCode.FORBIDDEN, e.message ?: "Challenge party mismatch")).build()
}

/** ADR-0335 D1: 403, like a party mismatch — the caller may not spend this challenge at all. */
@Provider
class ScaConsumerScopeViolationMapper : ExceptionMapper<ScaConsumerScopeViolationException> {
    override fun toResponse(e: ScaConsumerScopeViolationException): Response =
        Response.status(Response.Status.FORBIDDEN)
            .entity(err(ErrorCode.FORBIDDEN, e.message ?: "Challenge outside consumer scope")).build()
}

/** ADR-0385 D3: a scoped consumer raising a challenge outside its namespace — 403, nothing minted. */
@Provider
class ScaInitiateScopeViolationMapper : ExceptionMapper<ScaInitiateScopeViolationException> {
    override fun toResponse(e: ScaInitiateScopeViolationException): Response =
        Response.status(Response.Status.FORBIDDEN)
            .entity(err(ErrorCode.FORBIDDEN, e.message ?: "Challenge outside initiator scope")).build()
}

@Provider
class ScaDynamicLinkingMismatchMapper : ExceptionMapper<ScaDynamicLinkingMismatchException> {
    override fun toResponse(e: ScaDynamicLinkingMismatchException): Response = Response.status(Response.Status.CONFLICT)
        .entity(err(ErrorCode.VALIDATION_ERROR, e.message ?: "Dynamic linking mismatch")).build()
}

/** #10281 item 1: a device key belongs to a person, never to a company or trust. */
@Provider
class NonNaturalPersonEnrolmentMapper : ExceptionMapper<NonNaturalPersonEnrolmentException> {
    override fun toResponse(e: NonNaturalPersonEnrolmentException): Response = Response.status(UNPROCESSABLE_ENTITY)
        .entity(err(ErrorCode.VALIDATION_ERROR, e.message ?: "Device enrolment refused")).build()
}

/** Fail closed: the register could not say the party is a person, so nothing is enrolled. */
@Provider
class PartyRegisterUnavailableMapper : ExceptionMapper<PartyRegisterUnavailableException> {
    override fun toResponse(e: PartyRegisterUnavailableException): Response =
        Response.status(Response.Status.SERVICE_UNAVAILABLE)
            .entity(err(ErrorCode.INTERNAL_ERROR, e.message ?: "Party register unavailable").copy(status = 503)).build()
}

/** Customer self-service requires a resolved party; service identities remain subject to OPA. */
private fun SecurityIdentity.requirePartyOwnership(partyId: UUID) {
    if (hasRole("ROLE_OPERATOR") || hasRole("ROLE_ADMIN")) return
    val principalPartyId = principal?.name?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    if (hasRole("ROLE_CUSTOMER") && principalPartyId == null) {
        throw ForbiddenException("Customer party identity is required")
    }
    if (principalPartyId != null && principalPartyId != partyId) {
        throw ForbiddenException("Cannot access another party's SCA data")
    }
}

private const val CUSTOMER_EDGE_CLIENT = "openbank-edge"
private val REVOCATION_STAFF_ROLES = setOf("ROLE_OPERATOR", "ROLE_ADMIN")

/**
 * Who is revoking, from verified token claims and never from the principal name. Anyone who is neither
 * verified staff nor the verified customer edge is refused here too, so the answer does not depend on
 * policy enforcement being switched on. The edge also holds a staff role, hence the person check.
 */
private fun SecurityIdentity.revocationMode(): RevocationMode = when {
    ServiceAccountIdentity.isVerifiedPerson(this) && REVOCATION_STAFF_ROLES.any(::hasRole) -> RevocationMode.STAFF
    ServiceAccountIdentity.isClient(this, setOf(CUSTOMER_EDGE_CLIENT)) -> RevocationMode.CUSTOMER_PROOF
    else -> throw ForbiddenException("Only staff or the customer edge may revoke a device")
}

/** ADR-0335 D3: who (the consuming principal) spent whose (the data subject's) approval. */
internal suspend fun AuditEventPublisher.auditConsume(
    consumer: String?,
    partyId: UUID,
    challengeId: UUID,
    result: AuditResult,
) {
    publish(
        AuditEvent(
            actorId = consumer ?: "anonymous",
            actorType = "SERVICE",
            operation = "scaChallenge.consume",
            resourceType = "party",
            resourceId = partyId.toString(),
            result = result,
            channel = AuditChannel.API,
            payload = mapOf("challengeId" to challengeId.toString()),
        ),
    )
}
