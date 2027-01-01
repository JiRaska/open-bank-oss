// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.AppliedChange
import com.openbank.delegation.application.port.out.ApprovalLink
import com.openbank.delegation.application.port.out.ApprovalScaVerifier
import com.openbank.delegation.application.port.out.ApprovalSignatureChallengeConflict
import com.openbank.delegation.application.port.out.ApprovalSubmissionScope
import com.openbank.delegation.application.port.out.ApprovalSubmissionState
import com.openbank.delegation.application.port.out.BusinessSigningRepository
import com.openbank.delegation.application.port.out.DomesticSubmissionBinding
import com.openbank.delegation.application.port.out.DomesticSubmissionKey
import com.openbank.delegation.application.port.out.DomesticSubmissionMode
import com.openbank.delegation.application.port.out.InitiatorLink
import com.openbank.delegation.application.port.out.MandateDirectory
import com.openbank.delegation.application.port.out.MandateDirectoryUnavailableException
import com.openbank.delegation.application.port.out.ScaVerdict
import com.openbank.delegation.application.port.out.Transition
import com.openbank.delegation.application.port.out.TransitionContext
import com.openbank.delegation.domain.event.ApprovalCompleted
import com.openbank.delegation.domain.event.ApprovalExpired
import com.openbank.delegation.domain.event.ApprovalRejected
import com.openbank.delegation.domain.event.ApprovalRequested
import com.openbank.delegation.domain.event.ApprovalSigned
import com.openbank.delegation.domain.event.PaymentReleaseFailed
import com.openbank.delegation.domain.event.PaymentReleased
import com.openbank.delegation.domain.model.ApprovalKind
import com.openbank.delegation.domain.model.ApprovalRejection
import com.openbank.delegation.domain.model.ApprovalRequest
import com.openbank.delegation.domain.model.ApprovalSignature
import com.openbank.delegation.domain.model.ApprovalStatus
import com.openbank.delegation.domain.model.Iban
import com.openbank.delegation.domain.model.PaymentFacts
import com.openbank.delegation.domain.model.SignatureRefusal
import com.openbank.delegation.domain.model.SignatureRefusedException
import com.openbank.delegation.domain.model.SignerGroup
import com.openbank.delegation.domain.model.SigningAmount
import com.openbank.delegation.domain.model.SigningEvaluation
import com.openbank.delegation.domain.model.SigningPolicy
import com.openbank.delegation.domain.model.SigningPolicyEvaluator
import com.openbank.delegation.domain.model.SigningPolicyRule
import com.openbank.delegation.domain.model.TrustedPayee
import com.openbank.delegation.domain.model.TrustedPayeeStatus
import com.openbank.libs.domain.event.DomainEvent
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Every refusal on the signing boundary: an HTTP status, a stable machine code, a message. */
class BusinessSigningException(val status: Int, val code: String, message: String) : RuntimeException(message)

/** Serialises frozen payloads in ONE canonical form, so the SHA-256 a signer links to is reproducible. */
interface SigningPayloadCodec {
    fun canonical(value: Any?): String

    fun parseObject(json: String): Map<String, Any?>
}

/**
 * A held instruction: a PAYMENT, or a recurring outflow (STANDING_ORDER, SDD_MANDATE — #10281).
 * [amount] is null only for an SDD mandate without a maximum; [creditorIban] only for an SDD
 * mandate, whose creditor is a SEPA creditor identifier carried in [summaryExtras].
 */
data class PaymentApprovalCommand(
    val entityPartyId: UUID,
    val initiatorPartyId: UUID,
    val initiatorScaChallengeId: UUID,
    val amount: SigningAmount?,
    val creditorIban: String?,
    val creditorName: String?,
    val rail: String,
    val payload: Map<String, Any?>,
    val ttl: Duration?,
    val kind: ApprovalKind = ApprovalKind.PAYMENT,
    val summaryExtras: Map<String, Any?> = emptyMap(),
    val submissionCorrelation: String? = null,
    val submissionKey: DomesticSubmissionKey? = null,
    val creditorFromPaymentSession: Boolean = false,
) {
    init {
        require(kind.releasable) { "kind $kind is not a held instruction" }
        require(submissionKey == null || submissionCorrelation != null) {
            "submissionCorrelation is required with submissionKeyDigest"
        }
        require(submissionCorrelation == null || kind == ApprovalKind.PAYMENT && rail == "DOMESTIC") {
            "submissionCorrelation is only supported for held domestic payments"
        }
        require(!creditorFromPaymentSession || kind == ApprovalKind.PAYMENT && rail == "DOMESTIC") {
            "creditorFromPaymentSession is only supported for held domestic payments"
        }
        if (kind != ApprovalKind.SDD_MANDATE) {
            requireNotNull(amount) { "amount is required for $kind" }
            requireNotNull(creditorIban) { "creditorIban is required for $kind" }
        }
    }
}

data class DomesticSubmissionClaimCommand(
    val scope: ApprovalSubmissionScope,
    val amount: SigningAmount,
    val creditorIban: String,
    val payload: Map<String, Any?>,
    val enforceApprovalPolicy: Boolean,
)

data class ReleaseClaim(val claimToken: UUID, val payload: String, val originalSubmissionKeyDigest: String?)

data class PendingForHuman(val entities: List<PendingEntity>, val items: List<ApprovalRequest>)

data class PendingEntity(val entityPartyId: UUID, val entityName: String?, val count: Int, val oldestExpiresAt: Instant)

/**
 * ADR-0312 use cases. Every guard named in the spec's Rules section lives on one code path here
 * or in [ApprovalRequest] and is proven by a sabotage test:
 *  distinct signer / initiator-not-cosigner  → [ApprovalRequest.sign] ALREADY_SIGNED
 *  live mandate re-check                     → [requireLiveMandate] at sign, [claimRelease] at release
 *  dynamic-linking hash                      → [sign] consumes the challenge with [ApprovalLink]
 *  single-use release                        → [BusinessSigningRepository.claimRelease] CAS
 *  expiry                                    → [ApprovalRequest.sign] EXPIRED, [claimRelease], [expireDue]
 *  trusted-payee-only-after-approval         → payees are written only by [AppliedChange.AddPayee]
 *  policy-change-needs-full-round            → [createAdministrative] uses the strictest rule
 */
@ApplicationScoped
// Codes-as-exceptions keep each refusal a single visible line; payload maps are canonical JSON we wrote.
@Suppress(
    "TooManyFunctions",
    "ThrowsCount",
    "CastToNullableType",
    "CyclomaticComplexMethod",
    "SwallowedException",
    "LongMethod",
    "LargeClass",
)
class BusinessSigningService(
    private val repository: BusinessSigningRepository,
    private val mandates: MandateDirectory,
    private val sca: ApprovalScaVerifier,
    private val codec: SigningPayloadCodec,
    private val clock: Clock,
) {

    // ---------------------------------------------------------------- policy, groups, payees

    suspend fun effectivePolicy(entityPartyId: UUID): SigningPolicy =
        repository.findPolicy(entityPartyId) ?: SigningPolicy.derived(entityPartyId, liveMandates(entityPartyId))

    suspend fun groups(entityPartyId: UUID): List<SignerGroup> = repository.listGroups(entityPartyId)

    suspend fun trustedPayees(entityPartyId: UUID): List<TrustedPayee> = repository.listActivePayees(entityPartyId)

    suspend fun evaluate(
        entityPartyId: UUID,
        amount: SigningAmount,
        creditorIban: String,
        rail: String,
    ): SigningEvaluation {
        val register = liveMandates(entityPartyId)
        val active = register.mapTo(mutableSetOf()) { it.agentPartyId }
        val policy = repository.findPolicy(entityPartyId) ?: SigningPolicy.derived(entityPartyId, register)
        return SigningPolicyEvaluator.evaluatePayment(
            policy = policy,
            activeSignerIds = active,
            groups = repository.listGroups(entityPartyId).associateBy { it.id },
            trustedIbans = repository.listActivePayees(entityPartyId).mapTo(mutableSetOf()) { it.iban },
            payment = PaymentFacts(amount, Iban.normalize(creditorIban), rail),
        )
    }

    /** The evaluation for a held instruction of [kind] (ADR-0312 addendum, #10281). */
    suspend fun evaluateFor(
        kind: ApprovalKind,
        entityPartyId: UUID,
        amount: SigningAmount?,
        creditorIban: String?,
        rail: String,
    ): SigningEvaluation {
        if (kind == ApprovalKind.PAYMENT) {
            return evaluate(
                entityPartyId,
                requireNotNull(amount) { "amount is required" },
                requireNotNull(creditorIban) { "creditorIban is required" },
                rail,
            )
        }
        require(kind == ApprovalKind.STANDING_ORDER || kind == ApprovalKind.SDD_MANDATE) {
            "kind $kind is not evaluated per instruction"
        }
        // A standing order always has its per-execution amount; only an SDD mandate may lack one.
        if (kind == ApprovalKind.STANDING_ORDER) requireNotNull(amount) { "amount is required for a standing order" }
        val register = liveMandates(entityPartyId)
        val policy = repository.findPolicy(entityPartyId) ?: SigningPolicy.derived(entityPartyId, register)
        return SigningPolicyEvaluator.evaluateRecurring(
            policy = policy,
            activeSignerIds = register.mapTo(mutableSetOf()) { it.agentPartyId },
            groups = repository.listGroups(entityPartyId).associateBy { it.id },
            amount = amount,
        )
    }

    // ---------------------------------------------------------------- creation

    suspend fun claimDomesticSubmission(cmd: DomesticSubmissionClaimCommand): DomesticSubmissionMode {
        val key = checkNotNull(cmd.scope.key)
        val fingerprint = sha256(codec.canonical(cmd.payload))
        val existing = repository.findSubmissionBinding(key)
        if (existing != null) return routeBoundSubmission(existing, cmd, fingerprint)

        if (repository.findSubmission(cmd.scope.copy(key = null)) != null) throw correlationReused()
        val selected = currentSubmissionMode(cmd)
        val candidate = DomesticSubmissionBinding(cmd.scope, fingerprint, selected)
        val bound = repository.bindSubmission(candidate)
        return if (bound == candidate) selected else routeBoundSubmission(bound, cmd, fingerprint)
    }

    private suspend fun routeBoundSubmission(
        bound: DomesticSubmissionBinding,
        cmd: DomesticSubmissionClaimCommand,
        fingerprint: String,
    ): DomesticSubmissionMode {
        requireSubmissionMatch(bound, cmd.scope, fingerprint)
        if (bound.mode == DomesticSubmissionMode.HELD && !cmd.enforceApprovalPolicy) {
            throw submissionPolicyChanged(bound.mode)
        }
        if (bound.mode == DomesticSubmissionMode.HELD && repository.findSubmission(cmd.scope) != null) return bound.mode
        if (bound.mode != currentSubmissionMode(cmd)) throw submissionPolicyChanged(bound.mode)
        return bound.mode
    }

    private suspend fun currentSubmissionMode(cmd: DomesticSubmissionClaimCommand): DomesticSubmissionMode {
        if (!cmd.enforceApprovalPolicy) return DomesticSubmissionMode.DIRECT
        val evaluation = evaluate(cmd.scope.entityPartyId, cmd.amount, cmd.creditorIban, "DOMESTIC")
        requireEligibleInitiator(cmd.scope.initiatorPartyId, evaluation)
        return if (evaluation.required > 1) DomesticSubmissionMode.HELD else DomesticSubmissionMode.DIRECT
    }

    private fun requireSubmissionMatch(
        bound: DomesticSubmissionBinding,
        scope: ApprovalSubmissionScope,
        fingerprint: String,
    ) {
        if (bound.scope != scope || bound.payloadSha256 != fingerprint) throw correlationReused()
    }

    private suspend fun requireHeldSubmission(scope: ApprovalSubmissionScope, payload: String) {
        val key = checkNotNull(scope.key)
        val bound = repository.findSubmissionBinding(key) ?: throw correlationReused()
        requireSubmissionMatch(bound, scope, sha256(payload))
        if (bound.mode != DomesticSubmissionMode.HELD) throw correlationReused()
    }

    private fun submissionPolicyChanged(mode: DomesticSubmissionMode): BusinessSigningException = when (mode) {
        DomesticSubmissionMode.DIRECT -> refused(
            CONFLICT,
            "DOMESTIC_DIRECT_NO_LONGER_AUTHORIZED",
            "current signing policy does not allow dispatch of this direct submission",
        )
        DomesticSubmissionMode.HELD -> refused(
            CONFLICT,
            "DOMESTIC_HELD_POLICY_CHANGED",
            "current signing policy does not allow creation of this held submission",
        )
    }

    suspend fun createPayment(cmd: PaymentApprovalCommand): ApprovalRequest {
        val payload = codec.canonical(cmd.payload)
        val submission = cmd.submissionCorrelation?.let {
            ApprovalSubmissionScope(cmd.entityPartyId, cmd.initiatorPartyId, it, cmd.submissionKey)
        }
        if (submission?.key != null) requireHeldSubmission(submission, payload)
        findPaymentReplay(cmd, payload, submission)?.let { return it }
        val now = clock.instant()
        val evaluation = evaluateFor(cmd.kind, cmd.entityPartyId, cmd.amount, cmd.creditorIban, cmd.rail)
        requireEligibleInitiator(cmd.initiatorPartyId, evaluation)
        if (submission?.key != null && evaluation.required <= 1) {
            return matchingSubmission(submission, payload) ?: throw submissionPolicyChanged(DomesticSubmissionMode.HELD)
        }
        requireSatisfiable(evaluation)
        val link = InitiatorLink(
            cmd.amount,
            requireNotNull(cmd.creditorIban ?: cmd.summaryExtras["creditorIdentifier"] as? String) {
                "the instruction names no creditor"
            },
            cmd.creditorFromPaymentSession,
            payeeVerificationRail = cmd.kind == ApprovalKind.PAYMENT && cmd.rail in PAYEE_VERIFICATION_RAILS,
        )
        when (sca.verifyConsumedInitiatorChallenge(cmd.initiatorScaChallengeId, cmd.initiatorPartyId, link)) {
            ScaVerdict.VERIFIED -> Unit
            ScaVerdict.REFUSED -> throw refused(
                FORBIDDEN,
                "SCA_NOT_VERIFIED",
                "initiator SCA challenge is not a consumed approval of this payment by this party",
            )
            ScaVerdict.UNAVAILABLE -> throw refused(UNAVAILABLE, "SCA_UNAVAILABLE", "sca-service could not be reached")
        }
        val summary = codec.canonical(
            linkedMapOf<String, Any?>(
                "amount" to cmd.amount?.amount?.toPlainString(),
                "currency" to cmd.amount?.currency,
                "creditorIban" to cmd.creditorIban?.let { Iban.normalize(it) },
                "creditorName" to cmd.creditorName,
                "rail" to cmd.rail,
            ).apply { putAll(cmd.summaryExtras) }.filterValues { it != null },
        )
        val base = newRequest(
            cmd.entityPartyId,
            cmd.kind,
            payload,
            summary,
            evaluation,
            cmd.initiatorPartyId,
            now,
            cmd.ttl,
        )
            .withNames()
        // The initiator's own SCA is the first signature (ADR-0312).
        val request = base.sign(cmd.initiatorPartyId, cmd.initiatorScaChallengeId, now)
        val events = mutableListOf(event(ApprovalRequested.EVENT_TYPE, request, cmd.initiatorPartyId, now))
        if (request.status == ApprovalStatus.APPROVED) events += event(ApprovalCompleted.EVENT_TYPE, request, null, now)
        val created = try {
            if (submission == null) {
                repository.create(request, events)
                true
            } else {
                repository.createWithSubmission(request, events, submission)
            }
        } catch (_: ApprovalSignatureChallengeConflict) {
            // A competing request committed this single-use SCA challenge before our transaction.
            return findPaymentReplay(cmd, payload, submission) ?: throw challengeUsed()
        }
        if (created) return request
        return matchingSubmission(checkNotNull(submission), payload) ?: throw correlationReused()
    }

    suspend fun lookupSubmission(scope: ApprovalSubmissionScope): ApprovalSubmissionState? =
        repository.findSubmission(scope)

    private suspend fun findPaymentReplay(
        cmd: PaymentApprovalCommand,
        payload: String,
        submission: ApprovalSubmissionScope?,
    ): ApprovalRequest? {
        submission?.let { matchingSubmission(it, payload)?.let { replay -> return replay } }
        val existing = repository.findBySignatureChallenge(cmd.initiatorScaChallengeId) ?: return null
        if (submission != null) {
            // The request and its receipt may have committed since the first read.
            return matchingSubmission(submission, payload) ?: throw challengeUsed()
        }
        val initiatorChallenge = existing.signatures.any {
            it.partyId == cmd.initiatorPartyId && it.scaChallengeId == cmd.initiatorScaChallengeId
        }
        val sameParties = existing.entityPartyId == cmd.entityPartyId &&
            existing.initiatorPartyId == cmd.initiatorPartyId
        val sameInstruction = existing.kind == cmd.kind && existing.payload == payload
        if (sameParties && initiatorChallenge && sameInstruction) return existing
        throw challengeUsed()
    }

    private suspend fun matchingSubmission(scope: ApprovalSubmissionScope, payload: String): ApprovalRequest? {
        val state = repository.findSubmission(scope) ?: return null
        val request = checkNotNull(repository.find(scope.entityPartyId, state.approvalId))
        if (request.payload != payload) throw correlationReused()
        return request
    }

    private fun challengeUsed() =
        refused(CONFLICT, "SCA_CHALLENGE_USED", "that SCA challenge has already authorised another request")

    private fun correlationReused() =
        refused(CONFLICT, "SUBMISSION_CORRELATION_REUSED", "submission correlation already belongs to another request")

    suspend fun proposePolicy(
        entityPartyId: UUID,
        initiatorPartyId: UUID,
        rules: List<SigningPolicyRule>,
        cap: SigningAmount?,
    ): ApprovalRequest {
        // Validates the proposal before anyone is asked to sign it.
        require(cap == null || cap.fitsTrustedPayeeCap()) {
            "trustedPayeeCap must have at most 15 integer digits and 4 decimal places"
        }
        SigningPolicy(entityPartyId = entityPartyId, version = 1, rules = rules, trustedPayeeCap = cap)
        val payload =
            mapOf("change" to "POLICY", "rules" to rules.map { it.toMap() }, "trustedPayeeCap" to cap?.toMap())
        return createAdministrative(entityPartyId, ApprovalKind.POLICY_CHANGE, initiatorPartyId, payload)
    }

    suspend fun proposeGroup(entityPartyId: UUID, initiatorPartyId: UUID, group: SignerGroup): ApprovalRequest {
        @Suppress("UNCHECKED_CAST")
        val pending = openAdministrative(entityPartyId, ApprovalKind.POLICY_CHANGE)
            .any { (codec.parseObject(it.payload)["group"] as Map<String, Any?>?)?.get("id") == group.id }
        if (pending) {
            throw refused(
                CONFLICT,
                "SIGNER_GROUP_CHANGE_PENDING",
                "a change to that group is already waiting for signatures",
            )
        }
        val payload = mapOf(
            "change" to "SIGNER_GROUP",
            "group" to
                mapOf(
                    "id" to group.id,
                    "name" to group.name,
                    "memberPartyIds" to group.memberPartyIds.map { it.toString() }.sorted(),
                ),
        )
        return createAdministrative(entityPartyId, ApprovalKind.POLICY_CHANGE, initiatorPartyId, payload)
    }

    suspend fun proposePayeeAdd(
        entityPartyId: UUID,
        initiatorPartyId: UUID,
        iban: String,
        name: String,
        bic: String?,
    ): ApprovalRequest {
        require(name.isNotBlank() && name.length <= MAX_PAYEE_NAME) { "name must be 1..$MAX_PAYEE_NAME characters" }
        val normalized = Iban.normalize(iban)
        if (repository.listActivePayees(entityPartyId).any { it.iban == normalized }) {
            throw refused(CONFLICT, "PAYEE_ALREADY_TRUSTED", "that account is already a trusted payee")
        }
        if (openAdministrative(entityPartyId, ApprovalKind.PAYEE_ADD).any {
                codec.parseObject(it.payload)["iban"] ==
                    normalized
            }
        ) {
            throw refused(CONFLICT, "PAYEE_CHANGE_PENDING", "adding that account is already waiting for signatures")
        }
        val payload = mapOf("iban" to normalized, "name" to name.trim(), "bic" to bic?.trim()?.uppercase())
        return createAdministrative(entityPartyId, ApprovalKind.PAYEE_ADD, initiatorPartyId, payload)
    }

    suspend fun proposePayeeRemove(entityPartyId: UUID, initiatorPartyId: UUID, payeeId: UUID): ApprovalRequest {
        val payee = repository.findPayee(entityPartyId, payeeId)?.takeIf { it.status == TrustedPayeeStatus.ACTIVE }
            ?: throw refused(NOT_FOUND, "PAYEE_NOT_FOUND", "trusted payee $payeeId not found")
        val payload = mapOf("trustedPayeeId" to payee.id.toString(), "iban" to payee.iban, "name" to payee.name)
        return createAdministrative(entityPartyId, ApprovalKind.PAYEE_REMOVE, initiatorPartyId, payload)
    }

    /**
     * POLICY_CHANGE / PAYEE_ADD / PAYEE_REMOVE need the policy's FULL round — the strictest rule —
     * and no signature is recorded at creation: the initiator signs through [sign] like everyone
     * else, with a challenge linked to this request's id and hash.
     */
    private suspend fun createAdministrative(
        entityPartyId: UUID,
        kind: ApprovalKind,
        initiatorPartyId: UUID,
        payload: Map<String, Any?>,
    ): ApprovalRequest {
        val now = clock.instant()
        val register = liveMandates(entityPartyId)
        val active = register.mapTo(mutableSetOf()) { it.agentPartyId }
        val policy = repository.findPolicy(entityPartyId) ?: SigningPolicy.derived(entityPartyId, register)
        val evaluation = SigningPolicyEvaluator.evaluateAdministrative(
            policy,
            active,
            repository.listGroups(entityPartyId).associateBy {
                it.id
            },
        )
        requireEligibleInitiator(initiatorPartyId, evaluation)
        requireSatisfiable(evaluation)
        val canonical = codec.canonical(payload)
        val request = newRequest(
            entityPartyId,
            kind,
            canonical,
            canonical,
            evaluation,
            initiatorPartyId,
            now,
            null,
        ).withNames()
            .copy(
                status = ApprovalStatus.AWAITING_INITIATOR,
                expiresAt = now.plus(Duration.ofMinutes(ApprovalRequest.AWAITING_INITIATOR_TTL_MINUTES)),
            )
        // No event: co-signers hear about it only once the initiator has signed (contract pin 1).
        repository.create(request, emptyList())
        return request
    }

    private suspend fun openAdministrative(entityPartyId: UUID, kind: ApprovalKind): List<ApprovalRequest> = (
        repository.list(entityPartyId, ApprovalStatus.AWAITING_INITIATOR, LIST_LIMIT) +
            repository.list(entityPartyId, ApprovalStatus.PENDING, LIST_LIMIT)
        )
        .filter { it.kind == kind && !it.isExpiredAt(clock.instant()) }

    // ---------------------------------------------------------------- reads

    suspend fun get(entityPartyId: UUID, id: UUID): ApprovalRequest = repository.find(entityPartyId, id)
        ?: throw refused(NOT_FOUND, "APPROVAL_NOT_FOUND", "approval request $id not found")

    suspend fun list(
        entityPartyId: UUID,
        status: ApprovalStatus?,
        signer: UUID?,
        initiator: UUID?,
    ): List<ApprovalRequest> = repository.list(entityPartyId, status, LIST_LIMIT)
        .filter { signer == null || signer in it.eligibleSignerIds || signer == it.initiatorPartyId }
        .filter { initiator == null || it.initiatorPartyId == initiator }

    /** Everything waiting for THIS human's signature, across every entity they can sign for now. */
    suspend fun pendingFor(humanPartyId: UUID): PendingForHuman {
        val now = clock.instant()
        // An unreadable register is a 503 like every other mandate read here (liveMandates), never
        // an unmapped 500 — and never an empty list, which would read as "nothing waits for you".
        val entities = try {
            mandates.actingFor(humanPartyId)
        } catch (e: MandateDirectoryUnavailableException) {
            throw refused(UNAVAILABLE, "MANDATES_UNAVAILABLE", e.message ?: "party-service could not be reached")
        }
        if (entities.isEmpty()) return PendingForHuman(emptyList(), emptyList())
        val names = entities.associate { it.entityPartyId to it.name }
        val items = repository.listPending(names.keys, LIST_LIMIT)
            .filter { humanPartyId in it.eligibleSignerIds && humanPartyId !in it.signerIds && !it.isExpiredAt(now) }
            .sortedBy { it.expiresAt }
        val grouped = items.groupBy { it.entityPartyId }.map { (entity, rows) ->
            PendingEntity(entity, names[entity], rows.size, rows.minOf { it.expiresAt })
        }.sortedBy { it.oldestExpiresAt }
        return PendingForHuman(grouped, items)
    }

    // ---------------------------------------------------------------- signing

    suspend fun sign(entityPartyId: UUID, id: UUID, partyId: UUID, scaChallengeId: UUID): ApprovalRequest {
        val now = clock.instant()
        val current = get(entityPartyId, id)
        // Cheap guards first, so a doomed attempt never spends the signer's SCA ceremony.
        signatureGuard { current.sign(partyId, scaChallengeId, now) }
        requireLiveMandate(entityPartyId, partyId)
        val link = ApprovalLink(
            approvalRequestId = current.id,
            payloadSha256 = current.payloadSha256,
            amount = current.paymentAmount(),
            creditorIban = current.paymentCreditorIban(),
        )
        when (sca.consumeApprovalChallenge(scaChallengeId, partyId, link)) {
            ScaVerdict.VERIFIED -> Unit
            ScaVerdict.REFUSED -> throw refused(
                FORBIDDEN,
                "SCA_NOT_LINKED",
                "SCA challenge is not linked to this approval request and payload",
            )
            ScaVerdict.UNAVAILABLE -> throw refused(UNAVAILABLE, "SCA_UNAVAILABLE", "sca-service could not be reached")
        }
        return repository.transition(entityPartyId, id) { fresh, context ->
            val first = fresh.status == ApprovalStatus.AWAITING_INITIATOR
            val signed = signatureGuard { fresh.sign(partyId, scaChallengeId, now) }.let {
                // The initiator's confirmation opens the real round: its full lifetime starts now.
                if (first) it.copy(expiresAt = now.plus(Duration.ofHours(ApprovalRequest.DEFAULT_TTL_HOURS))) else it
            }
            val type = if (first) ApprovalRequested.EVENT_TYPE else ApprovalSigned.EVENT_TYPE
            val events = mutableListOf<DomainEvent>(event(type, signed, partyId, now))
            if (signed.status != ApprovalStatus.APPROVED) return@transition Transition(signed, events)
            completion(signed, context, now, events)
        }
    }

    suspend fun reject(entityPartyId: UUID, id: UUID, partyId: UUID, reason: String?): ApprovalRequest {
        val now = clock.instant()
        val trimmed = reason?.trim()?.takeIf { it.isNotEmpty() }
        require(trimmed == null || trimmed.length <= MAX_REASON) { "reason must be at most $MAX_REASON characters" }
        signatureGuard { get(entityPartyId, id).reject(partyId, trimmed, now) }
        requireLiveMandate(entityPartyId, partyId)
        return repository.transition(entityPartyId, id) { fresh, _ ->
            val rejected = signatureGuard { fresh.reject(partyId, trimmed, now) }
            Transition(rejected, listOf(event(ApprovalRejected.EVENT_TYPE, rejected, partyId, now)))
        }
    }

    // ---------------------------------------------------------------- release

    /**
     * The single-use release. Mandates are re-checked LIVE for every counted signer before the CAS:
     * a signer removed from the register since signing no longer counts, and a round that drops
     * below N is refused rather than executed.
     */
    suspend fun claimRelease(entityPartyId: UUID, id: UUID, domesticRoute: Boolean): ReleaseClaim {
        val now = clock.instant()
        val request = get(entityPartyId, id)
        if (!request.kind.releasable) {
            throw refused(CONFLICT, "NOT_RELEASABLE", "only a held instruction is released")
        }
        if (domesticRoute && codec.parseObject(request.payload)["rail"] != "DOMESTIC") {
            throw refused(CONFLICT, "WRONG_RELEASE_ROUTE", "this approval does not use the domestic rail")
        }
        when {
            request.status == ApprovalStatus.RELEASED || request.status == ApprovalStatus.RELEASE_FAILED ->
                throw refused(CONFLICT, "ALREADY_CLAIMED", "approval request $id was already released")
            request.status != ApprovalStatus.APPROVED ->
                throw refused(CONFLICT, "NOT_APPROVED", "approval request $id is ${request.status}")
            request.isExpiredAt(
                now,
            ) -> throw refused(CONFLICT, "EXPIRED", "approval request $id expired at ${request.expiresAt}")
        }
        val active = liveMandates(entityPartyId).mapTo(mutableSetOf()) { it.agentPartyId }
        val stillValid = request.copy(signatures = request.signatures.filter { it.partyId in active })
        if (!stillValid.satisfied) {
            throw refused(
                CONFLICT,
                "MANDATE_LAPSED",
                "a signer no longer holds an active mandate; the round is incomplete",
            )
        }
        // Read the immutable link before taking the one-shot claim so a read failure leaves it retryable.
        val originalKeyDigest = repository.findDomesticReleaseKeyDigest(entityPartyId, id)
        if (originalKeyDigest != null && !domesticRoute) {
            throw refused(FORBIDDEN, "RELEASE_CALLER_NOT_ALLOWED", "caller does not support bound domestic release")
        }
        val token = Ids.randomId()
        if (!repository.claimRelease(entityPartyId, id, token, now)) {
            throw refused(CONFLICT, "ALREADY_CLAIMED", "approval request $id was already released")
        }
        return ReleaseClaim(token, request.payload, originalKeyDigest)
    }

    suspend fun recordReleaseResult(
        entityPartyId: UUID,
        id: UUID,
        ok: Boolean,
        releaseRef: String?,
        error: String?,
        claimToken: UUID?,
    ): ApprovalRequest {
        val now = clock.instant()
        if (ok) {
            require(!releaseRef.isNullOrBlank() && releaseRef.length <= MAX_REF) {
                "releaseRef is required when ok"
            }
        }
        val message = error?.take(MAX_REASON)
        return repository.transition(entityPartyId, id) { fresh, _ ->
            if (claimToken != null && fresh.claimToken != claimToken) {
                throw refused(CONFLICT, "CLAIM_TOKEN_MISMATCH", "claim token does not match the winning claim")
            }
            val recorded = fresh.releaseRef != null || fresh.status == ApprovalStatus.RELEASE_FAILED
            if (fresh.status != ApprovalStatus.RELEASED && fresh.status != ApprovalStatus.RELEASE_FAILED) {
                throw refused(CONFLICT, "NOT_CLAIMED", "approval request $id has not been claimed")
            }
            if (recorded) {
                val same = if (ok) fresh.releaseRef == releaseRef else fresh.status == ApprovalStatus.RELEASE_FAILED
                if (!same) {
                    throw refused(
                        CONFLICT,
                        "RESULT_ALREADY_RECORDED",
                        "a different release result is already recorded",
                    )
                }
                return@transition Transition(fresh, emptyList())
            }
            if (ok) {
                val done = fresh.copy(releaseRef = releaseRef)
                Transition(done, listOf(event(PaymentReleased.EVENT_TYPE, done, null, now, releaseRef = releaseRef)))
            } else {
                val failed = fresh.copy(
                    status = ApprovalStatus.RELEASE_FAILED,
                    releaseError =
                    message ?: "rail rejected the payment",
                )
                Transition(
                    failed,
                    listOf(event(PaymentReleaseFailed.EVENT_TYPE, failed, null, now, reason = failed.releaseError)),
                )
            }
        }
    }

    // ---------------------------------------------------------------- expiry

    /** Called by the scheduler. Expired = nothing executes: PENDING, and APPROVED-but-unclaimed payments. */
    suspend fun expireDue(): Int {
        val now = clock.instant()
        var expired = 0
        for (candidate in repository.findExpirable(now, EXPIRY_BATCH)) {
            val result = repository.transition(candidate.entityPartyId, candidate.id) { fresh, _ ->
                val expirable = fresh.isExpiredAt(now) &&
                    (
                        fresh.status == ApprovalStatus.PENDING ||
                            fresh.status == ApprovalStatus.AWAITING_INITIATOR ||
                            (fresh.status == ApprovalStatus.APPROVED && fresh.kind.releasable)
                        )
                if (!expirable) return@transition Transition(fresh, emptyList())
                val next = fresh.copy(status = ApprovalStatus.EXPIRED)
                // An unsigned request was never announced, so its expiry is silent too.
                val events = if (fresh.status ==
                    ApprovalStatus.AWAITING_INITIATOR
                ) {
                    emptyList()
                } else {
                    listOf(event(ApprovalExpired.EVENT_TYPE, next, null, now))
                }
                Transition(next, events)
            }
            if (result.status == ApprovalStatus.EXPIRED) expired++
        }
        return expired
    }

    // ---------------------------------------------------------------- internals

    /**
     * An administrative change is applied in the SAME transaction as its last signature. A policy
     * change prepared against a version that has since moved is refused as SUPERSEDED, never
     * applied over a newer policy.
     */
    private fun completion(
        signed: ApprovalRequest,
        context: TransitionContext,
        now: Instant,
        events: MutableList<DomainEvent>,
    ): Transition {
        val payload = codec.parseObject(signed.payload)
        val change: AppliedChange? = when (signed.kind) {
            ApprovalKind.PAYMENT, ApprovalKind.STANDING_ORDER, ApprovalKind.SDD_MANDATE -> null
            ApprovalKind.PAYEE_ADD -> AppliedChange.AddPayee(
                TrustedPayee(
                    id = Ids.newId(),
                    entityPartyId = signed.entityPartyId,
                    iban = payload["iban"] as String,
                    name = payload["name"] as String,
                    bic = payload["bic"] as String?,
                    addedAt = now,
                    addedByApprovalId = signed.id,
                    status = TrustedPayeeStatus.ACTIVE,
                ),
            )
            ApprovalKind.PAYEE_REMOVE -> AppliedChange.RemovePayee(
                UUID.fromString(payload["trustedPayeeId"] as String),
                signed.id,
                now,
            )
            ApprovalKind.POLICY_CHANGE -> {
                policyChangeRefusal(signed, payload, context)?.let { reason ->
                    val refused = signed.copy(
                        status = ApprovalStatus.REJECTED,
                        rejection = ApprovalRejection(null, reason, now),
                    )
                    events += event(ApprovalRejected.EVENT_TYPE, refused, null, now, reason = reason)
                    return Transition(refused, events)
                }
                policyChange(signed, payload, now)
            }
        }
        events += event(ApprovalCompleted.EVENT_TYPE, signed, null, now)
        return Transition(signed, events, change)
    }

    /** Why a fully signed policy change is not applied. What is stored must equal what was signed. */
    @Suppress("UNCHECKED_CAST")
    private fun policyChangeRefusal(
        signed: ApprovalRequest,
        payload: Map<String, Any?>,
        context: TransitionContext,
    ): String? {
        val cap = (payload["trustedPayeeCap"] as Map<String, Any?>?)?.let { amountFromMap(it) }
        return when {
            context.currentPolicyVersion != signed.policyVersion -> SUPERSEDED
            cap != null && !cap.fitsTrustedPayeeCap() -> CAP_OUT_OF_RANGE
            else -> null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun policyChange(signed: ApprovalRequest, payload: Map<String, Any?>, now: Instant): AppliedChange =
        when (payload["change"]) {
            "POLICY" -> AppliedChange.ReplacePolicy(
                SigningPolicy(
                    entityPartyId = signed.entityPartyId,
                    version = signed.policyVersion + 1,
                    rules = (payload["rules"] as List<Map<String, Any?>>).map { ruleFromMap(it) },
                    trustedPayeeCap = (payload["trustedPayeeCap"] as Map<String, Any?>?)?.let { amountFromMap(it) },
                    updatedAt = now,
                    updatedByApprovalId = signed.id,
                ),
            )
            "SIGNER_GROUP" -> {
                val group = payload["group"] as Map<String, Any?>
                AppliedChange.UpsertGroup(
                    SignerGroup(
                        id = group["id"] as String,
                        entityPartyId = signed.entityPartyId,
                        name = group["name"] as String,
                        memberPartyIds = (group["memberPartyIds"] as List<String>).mapTo(mutableSetOf()) {
                            UUID.fromString(it)
                        },
                    ),
                    signed.id,
                    now,
                )
            }
            else -> error("unknown policy change ${payload["change"]}")
        }

    private fun newRequest(
        entityPartyId: UUID,
        kind: ApprovalKind,
        payload: String,
        summary: String?,
        evaluation: SigningEvaluation,
        initiatorPartyId: UUID,
        now: Instant,
        ttl: Duration?,
    ): ApprovalRequest {
        val lifetime = ttl ?: Duration.ofHours(ApprovalRequest.DEFAULT_TTL_HOURS)
        require(
            !lifetime.isNegative && !lifetime.isZero && lifetime <= Duration.ofHours(ApprovalRequest.DEFAULT_TTL_HOURS),
        ) {
            "expiry must be within ${ApprovalRequest.DEFAULT_TTL_HOURS} hours"
        }
        return ApprovalRequest(
            id = Ids.newId(),
            entityPartyId = entityPartyId,
            kind = kind,
            payload = payload,
            payloadSha256 = sha256(payload),
            summary = summary,
            policyVersion = evaluation.policyVersion,
            required = evaluation.required,
            eligibleSignerIds = evaluation.eligibleSignerIds,
            mustIncludeGroupId = evaluation.mustIncludeGroupId,
            mustIncludeSignerIds = evaluation.mustIncludeSignerIds,
            initiatorPartyId = initiatorPartyId,
            signatures = emptyList<ApprovalSignature>(),
            status = ApprovalStatus.PENDING,
            rejection = null,
            expiresAt = now.plus(lifetime),
            createdAt = now,
        )
    }

    private fun event(
        type: String,
        request: ApprovalRequest,
        actor: UUID?,
        now: Instant,
        reason: String? = request.rejection?.reason,
        releaseRef: String? = request.releaseRef,
    ): DomainEvent {
        val signers = request.signatures.map { it.partyId }
        val recipients = when (type) {
            ApprovalRequested.EVENT_TYPE -> (request.eligibleSignerIds - request.signerIds - request.initiatorPartyId)
            else -> request.eligibleSignerIds + request.initiatorPartyId
        }.sorted()
        val summary = request.summary?.let { codec.parseObject(it) }.orEmpty()
        val amount = if (request.kind.releasable) summary["amount"] as String? else null
        val currency = if (request.kind.releasable) summary["currency"] as String? else null
        val payeeName = (summary["creditorName"] ?: summary["name"]) as String?
        val a = EventArgs(request, actor, recipients, signers, summary, reason, releaseRef, now)
        return when (type) {
            ApprovalRequested.EVENT_TYPE -> a.run {
                ApprovalRequested(
                    r.id,
                    r.entityPartyId,
                    r.kind,
                    r.status,
                    r.required,
                    r.collected,
                    r.initiatorPartyId,
                    actor,
                    recipients,
                    signers,
                    r.expiresAt,
                    r.payloadSha256,
                    summary,
                    reason,
                    releaseRef,
                    now,
                    r.id,
                    type,
                    r.entityName,
                    r.initiatorName,
                    amount,
                    currency,
                    payeeName,
                )
            }
            ApprovalSigned.EVENT_TYPE -> a.run {
                ApprovalSigned(
                    r.id,
                    r.entityPartyId,
                    r.kind,
                    r.status,
                    r.required,
                    r.collected,
                    r.initiatorPartyId,
                    actor,
                    recipients,
                    signers,
                    r.expiresAt,
                    r.payloadSha256,
                    summary,
                    reason,
                    releaseRef,
                    now,
                    r.id,
                    type,
                    r.entityName,
                    r.initiatorName,
                    amount,
                    currency,
                    payeeName,
                )
            }
            ApprovalCompleted.EVENT_TYPE -> a.run {
                ApprovalCompleted(
                    r.id,
                    r.entityPartyId,
                    r.kind,
                    r.status,
                    r.required,
                    r.collected,
                    r.initiatorPartyId,
                    actor,
                    recipients,
                    signers,
                    r.expiresAt,
                    r.payloadSha256,
                    summary,
                    reason,
                    releaseRef,
                    now,
                    r.id,
                    type,
                    r.entityName,
                    r.initiatorName,
                    amount,
                    currency,
                    payeeName,
                )
            }
            ApprovalRejected.EVENT_TYPE -> a.run {
                ApprovalRejected(
                    r.id,
                    r.entityPartyId,
                    r.kind,
                    r.status,
                    r.required,
                    r.collected,
                    r.initiatorPartyId,
                    actor,
                    recipients,
                    signers,
                    r.expiresAt,
                    r.payloadSha256,
                    summary,
                    reason,
                    releaseRef,
                    now,
                    r.id,
                    type,
                    r.entityName,
                    r.initiatorName,
                    amount,
                    currency,
                    payeeName,
                )
            }
            ApprovalExpired.EVENT_TYPE -> a.run {
                ApprovalExpired(
                    r.id,
                    r.entityPartyId,
                    r.kind,
                    r.status,
                    r.required,
                    r.collected,
                    r.initiatorPartyId,
                    actor,
                    recipients,
                    signers,
                    r.expiresAt,
                    r.payloadSha256,
                    summary,
                    reason,
                    releaseRef,
                    now,
                    r.id,
                    type,
                    r.entityName,
                    r.initiatorName,
                    amount,
                    currency,
                    payeeName,
                )
            }
            PaymentReleased.EVENT_TYPE -> a.run {
                PaymentReleased(
                    r.id,
                    r.entityPartyId,
                    r.kind,
                    r.status,
                    r.required,
                    r.collected,
                    r.initiatorPartyId,
                    actor,
                    recipients,
                    signers,
                    r.expiresAt,
                    r.payloadSha256,
                    summary,
                    reason,
                    releaseRef,
                    now,
                    r.id,
                    type,
                    r.entityName,
                    r.initiatorName,
                    amount,
                    currency,
                    payeeName,
                )
            }
            PaymentReleaseFailed.EVENT_TYPE -> a.run {
                PaymentReleaseFailed(
                    r.id,
                    r.entityPartyId,
                    r.kind,
                    r.status,
                    r.required,
                    r.collected,
                    r.initiatorPartyId,
                    actor,
                    recipients,
                    signers,
                    r.expiresAt,
                    r.payloadSha256,
                    summary,
                    reason,
                    releaseRef,
                    now,
                    r.id,
                    type,
                    r.entityName,
                    r.initiatorName,
                    amount,
                    currency,
                    payeeName,
                )
            }
            else -> error("unknown approval event $type")
        }
    }

    private data class EventArgs(
        val r: ApprovalRequest,
        val actor: UUID?,
        val recipients: List<UUID>,
        val signers: List<UUID>,
        val summary: Map<String, Any?>,
        val reason: String?,
        val releaseRef: String?,
        val now: Instant,
    )

    /** Display names for the notification copy only — a lookup failure leaves them null. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private suspend fun ApprovalRequest.withNames(): ApprovalRequest {
        val entity = try {
            mandates.entityName(entityPartyId)
        } catch (e: Exception) {
            null
        }
        val initiator = try {
            mandates.personName(initiatorPartyId)
        } catch (e: Exception) {
            null
        }
        return copy(entityName = entity?.take(MAX_NAME), initiatorName = initiator?.take(MAX_NAME))
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun liveMandates(entityPartyId: UUID) = try {
        mandates.activeMandates(entityPartyId)
    } catch (e: MandateDirectoryUnavailableException) {
        throw refused(UNAVAILABLE, "MANDATES_UNAVAILABLE", e.message ?: "party-service could not be reached")
    }

    /** The live mandate re-check at signing: the register as it is NOW, not at request creation. */
    private suspend fun requireLiveMandate(entityPartyId: UUID, partyId: UUID) {
        if (liveMandates(entityPartyId).none { it.agentPartyId == partyId }) {
            throw refused(FORBIDDEN, "MANDATE_NOT_ACTIVE", "party does not hold an active mandate for this entity")
        }
    }

    private fun requireEligibleInitiator(initiator: UUID, evaluation: SigningEvaluation) {
        if (initiator !in evaluation.eligibleSignerIds) {
            throw refused(FORBIDDEN, "NOT_ELIGIBLE", "initiator is not an eligible signer for this entity")
        }
    }

    private fun requireSatisfiable(evaluation: SigningEvaluation) {
        if (!evaluation.satisfiable) {
            throw refused(
                UNPROCESSABLE,
                "POLICY_UNSATISFIABLE",
                "the policy needs more distinct eligible signers than the register holds",
            )
        }
    }

    private inline fun <T> signatureGuard(block: () -> T): T = try {
        block()
    } catch (e: SignatureRefusedException) {
        throw when (e.refusal) {
            SignatureRefusal.NOT_ELIGIBLE -> refused(FORBIDDEN, e.refusal.name, e.message ?: "")
            else -> refused(CONFLICT, e.refusal.name, e.message ?: "")
        }
    }

    /**
     * The amount a co-signer's SCA is dynamically linked to. Null for an administrative change and
     * for an SDD mandate, whose creditor is a creditor identifier rather than the IBAN an APPROVAL
     * challenge links to — the payload hash still binds the whole instruction, creditor included.
     */
    private fun ApprovalRequest.paymentAmount(): SigningAmount? = if (!kind.releasable ||
        kind == ApprovalKind.SDD_MANDATE
    ) {
        null
    } else {
        summary?.let { codec.parseObject(it) }?.let { s ->
            val amount = s["amount"] as String? ?: return@let null
            SigningAmount(amount.toBigDecimal(), s["currency"] as String)
        }
    }

    /** The IBAN a co-signer's SCA is linked to; an SDD mandate's creditor is no IBAN, so none. */
    private fun ApprovalRequest.paymentCreditorIban(): String? = if (!kind.releasable || paymentAmount() == null) {
        null
    } else {
        summary?.let { codec.parseObject(it)["creditorIban"] as String? }
    }

    companion object {
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
        const val UNAVAILABLE = 503
        const val SUPERSEDED = "SUPERSEDED"
        const val CAP_OUT_OF_RANGE = "TRUSTED_PAYEE_CAP_OUT_OF_RANGE"
        private val PAYEE_VERIFICATION_RAILS = setOf("SEPA", "SEPA_INSTANT")
        private const val LIST_LIMIT = 200
        private const val EXPIRY_BATCH = 200
        private const val MAX_REASON = 500
        private const val MAX_REF = 200
        private const val MAX_PAYEE_NAME = 140
        private const val MAX_NAME = 200

        fun refused(status: Int, code: String, message: String) = BusinessSigningException(status, code, message)

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") {
                "%02x".format(it)
            }

        fun SigningAmount.toMap(): Map<String, Any?> = mapOf("amount" to amount.toPlainString(), "currency" to currency)

        fun SigningPolicyRule.toMap(): Map<String, Any?> = mapOf(
            "minAmount" to minAmount?.toMap(),
            "maxAmount" to maxAmount?.toMap(),
            "currency" to currency,
            "requiredSignatures" to requiredSignatures,
            "groupId" to groupId,
            "mustIncludeGroupId" to mustIncludeGroupId,
        )

        fun amountFromMap(map: Map<String, Any?>) =
            SigningAmount(map["amount"].toString().toBigDecimal(), map["currency"] as String)

        @Suppress("UNCHECKED_CAST")
        fun ruleFromMap(map: Map<String, Any?>) = SigningPolicyRule(
            minAmount = (map["minAmount"] as Map<String, Any?>?)?.let { amountFromMap(it) },
            maxAmount = (map["maxAmount"] as Map<String, Any?>?)?.let { amountFromMap(it) },
            currency = map["currency"] as String?,
            requiredSignatures = (map["requiredSignatures"] as Number).toInt(),
            groupId = map["groupId"] as String?,
            mustIncludeGroupId = map["mustIncludeGroupId"] as String?,
        )
    }
}
