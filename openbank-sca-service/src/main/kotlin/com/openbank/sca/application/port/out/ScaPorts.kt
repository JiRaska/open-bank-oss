// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.application.port.out

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.sca.domain.model.DeviceApprovalDecision
import com.openbank.sca.domain.model.EnrolledDevice
import com.openbank.sca.domain.model.ScaChallenge
import com.openbank.sca.domain.model.SignatureAlgorithm
import java.time.OffsetDateTime
import java.util.UUID

/** Outbound persistence port for the SCA challenge aggregate. */
interface ScaChallengeRepository {

    suspend fun save(challenge: ScaChallenge): ScaChallenge

    suspend fun findById(id: UUID): ScaChallenge?

    /** Live (PENDING, not yet expired) challenges awaiting a decision for [partyId] — newest first. */
    suspend fun findPendingByParty(partyId: UUID): List<ScaChallenge>

    /**
     * Atomically spend a completed, unexpired, unconsumed challenge. Returns true only for
     * the caller that spent it. The update increments the snapshot version, so an earlier
     * lifecycle read cannot subsequently erase this consumption marker.
     */
    suspend fun markConsumed(id: UUID): Boolean
}

/** Generates the one-time password presented to the user during step-up authentication. */
interface OtpGenerator {

    fun generate(): String
}

/** Outbound port for transient storage and verification of one-time passwords. */
interface OtpStore {

    suspend fun store(challengeId: UUID, otp: String, ttlSeconds: Long)

    suspend fun verify(challengeId: UUID, otp: String): Boolean

    suspend fun invalidate(challengeId: UUID)
}

/** Outbound port that maps an idempotency key to a previously created challenge id. */
interface ScaIdempotencyStore {

    suspend fun get(key: String): String?

    suspend fun save(key: String, challengeId: UUID, ttlSeconds: Long)
}

/** Outbound port for delivering SCA challenges to the user out-of-band (push). */
interface NotificationSender {

    suspend fun sendPushNotification(
        partyId: UUID,
        challengeId: UUID,
        message: String,
        mcpApprovalRequestId: String? = null,
    )
}

/** Durable store of device credentials enrolled to a party (ADR-0021). */
interface EnrolledDeviceRepository {

    /**
     * Persists [device] and its [outboxMessage] in ONE transaction, so a crash can never leave a
     * device enrolled with `sca.device_enrolled` lost (#8679). The predecessor `save(device)` was
     * called next to a separately-transacted `ScaOutboxRepository.save(message)`; measured on
     * `origin/main`, the device row carried xmin 751 and its outbox row xmin 752 — two writing
     * transactions. Same shape as `DocumentRepositoryPort`/`FxConversionRepository.saveWithOutbox`.
     */
    suspend fun saveWithOutbox(device: EnrolledDevice, outboxMessage: OutboxMessage): EnrolledDevice

    /** Revoke, cancel unconsumed approvals and append audit atomically; false means no owned device exists. */
    suspend fun revokeWithAudit(partyId: UUID, deviceId: UUID, actorId: String): Boolean

    /**
     * Revoke like [revokeWithAudit] and spend [challengeId] in the SAME transaction. The challenge is
     * re-checked on its locked row ([ScaChallenge.deviceRevocationRefusal]) and consumed before the
     * revocation cancels the device's other approvals, so the device being revoked may be the one that
     * signed. Any outcome but [StepUpRevocationOutcome.REVOKED] leaves both the device and the challenge
     * as they were.
     */
    suspend fun revokeWithStepUp(
        partyId: UUID,
        deviceId: UUID,
        actorId: String,
        challengeId: UUID,
    ): StepUpRevocationOutcome

    suspend fun findByCredentialId(credentialId: String): EnrolledDevice?

    suspend fun findByPartyId(partyId: UUID): List<EnrolledDevice>
}

/** How a step-up-gated revocation ended. */
enum class StepUpRevocationOutcome {
    REVOKED,

    /** The device was revoked before; the challenge is valid and stays unspent. */
    ALREADY_REVOKED,

    /** No such device belongs to the party (unknown and foreign are the same answer). */
    NOT_FOUND,

    /** The locked challenge no longer authorises this revocation. */
    CHALLENGE_REFUSED,
}

/**
 * Durable store of signature-verified decisions, keyed by challenge id. Authorization
 * expiry does not delete evidence. Acceptance and its audit event must commit together.
 */
interface ScaDecisionStore {

    /** Atomically retain the first eligible decision and its audit event; false means it cannot be accepted. */
    suspend fun record(decision: DeviceApprovalDecision, ttlSeconds: Long): Boolean

    suspend fun find(challengeId: UUID): DeviceApprovalDecision?
}

/**
 * Deletes signed device-decision evidence that has outlived its retention period. Separate from
 * [ScaDecisionStore] so the ceremony path cannot reach a delete, and so a retention change never
 * touches the decision contract.
 */
interface ScaDecisionEvidencePurge {

    /**
     * Delete at most [batchSize] decision rows decided strictly before [cutoff], oldest first, and
     * return how many were deleted. Idempotent: a row already gone is simply not counted.
     */
    suspend fun purgeDecidedBefore(cutoff: OffsetDateTime, batchSize: Int): Int
}

/**
 * Verifies a device's cryptographic assertion over the dynamic-linking payload.
 * Implementations must **fail closed**: any malformed key/signature returns false,
 * never throws through to a success path.
 */
interface DeviceAssertionVerifier {

    fun verify(
        publicKeySpkiB64: String,
        algorithm: SignatureAlgorithm,
        payload: ByteArray,
        signatureB64: String,
    ): Boolean
}

/**
 * The register's answer to "is this party a natural person?" (#10281 item 1). A device key is a
 * PERSON's credential: enrolling one to a company let whoever held that key approve any challenge
 * raised for the company, with nothing attributing the approval to a human.
 */
interface PartyTypeLookup {

    /**
     * The party's register type (`INDIVIDUAL`, `SOLE_TRADER`, `COMPANY`, `TRUST`), or null when the
     * register has no such party. Throws when the register cannot be asked — callers fail closed.
     */
    suspend fun partyType(partyId: UUID): String?
}
class ScaConcurrentUpdateException(id: UUID) : IllegalStateException("SCA challenge $id was concurrently modified")

/**
 * Deletes operator maker/checker approvals (`sca_operator_approvals`, V15) whose authorization
 * expired before the retention cutoff. An expired approval is terminal in every status (an expired
 * PENDING one can never be decided or claimed); a still-live approval never matches, because the
 * cutoff lies in the past. Separate from
 * [com.openbank.libs.approval.ApprovalStore] so the four-eyes path can never reach a delete.
 */
interface ScaOperatorApprovalEvidencePurge {

    /**
     * Delete at most [batchSize] approvals whose `expires_at` is strictly before [cutoff],
     * oldest first, and return how many were deleted. Idempotent: a row already gone is not counted.
     */
    suspend fun purgeTerminalExpiredBefore(cutoff: OffsetDateTime, batchSize: Int): Int
}
