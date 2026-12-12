// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application

import com.openbank.audit.application.port.out.AnchorPq
import com.openbank.audit.application.port.out.AnchorSignature
import com.openbank.audit.application.port.out.AnchorSigner
import com.openbank.audit.domain.model.AuditAnchor
import com.openbank.audit.infrastructure.persistence.AuditAnchorRepository
import com.openbank.audit.infrastructure.persistence.AuditRepository
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Captures and verifies signed checkpoints over the audit hash chain (ADR-0031 D5).
 *
 * Periodically records the current chain head, signs it with an external key, and stores the
 * resulting [AuditAnchor]. Verification re-checks every anchor's signature AND confirms the
 * attested head still matches the live chain — catching a wholesale rewrite that an
 * internal-consistency walk ([AuditRepository.verifyChain]) alone cannot.
 */
@ApplicationScoped
class AuditAnchorService(
    private val auditRepo: AuditRepository,
    private val anchorRepo: AuditAnchorRepository,
    private val signer: AnchorSigner,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.audit.anchor.enabled", defaultValue = "true")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.audit.anchor.signing-required", defaultValue = "false")
    private val signingRequired: Boolean,
    private val domainMetrics: DomainMetrics,
    // ADR-0403 D5: the ML-DSA-87 half (signer only when format=dual) and the dual-required key marker.
    private val pq: AnchorPq,
) {
    private val log = Logger.getLogger(AuditAnchorService::class.java)
    private var liveness: WorkflowLivenessRecorder? = null

    /** Registers the boot-seeded ADR-0237 heartbeat before the first anchor capture. */
    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    @Scheduled(
        every = "\${openbank.audit.anchor.interval:1h}",
        delayed = "\${openbank.audit.anchor.initial-delay:30s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "audit-anchor-capture",
    )
    suspend fun captureScheduled() {
        if (!enabled) return
        // observed-by: this job's own ADR-0237 liveness gauge. `recordSuccess()` is on the SUCCESS
        // path only, so a permanently failing capture leaves the last-success age climbing until
        // WorkflowLivenessStale fires — the failure is visible, just not through a DLQ. Swallowing
        // is also the right call for the tick itself: this is an hourly @Scheduled sweep over the
        // chain head, not a consumed message, so nothing is lost by one failed tick — the next hour
        // re-reads the same head. Throwing would only kill the scheduler thread.
        runCatching { captureAnchor() }
            .onSuccess { liveness?.recordSuccess() }
            .onFailure { log.error("audit anchor capture failed", it) }
    }

    /**
     * Capture and sign a checkpoint over the current chain head. Returns null when the chain is
     * empty (nothing to attest yet). Development HMAC mode can retain an unsigned checkpoint for
     * diagnostics; required KMS mode aborts capture rather than recording a false attestation.
     */
    suspend fun captureAnchor(): AuditAnchor? {
        val head = auditRepo.chainHead() ?: return null
        val status = if (auditRepo.verifyChain().intact) STATUS_INTACT else STATUS_BROKEN
        val signedAt = clock.instant()
        val digest = AuditAnchor.digest(head.entryId, head.recordHash, head.count, status, signedAt)
        val signed = runCatching { signBoth(digest.toByteArray(Charsets.UTF_8)) }
            .onFailure { failure ->
                if (signingRequired) {
                    log.error("anchor signing failed; required signer prevents checkpoint capture", failure)
                } else {
                    log.warn("anchor signing failed; storing unsigned checkpoint", failure)
                }
            }
            .getOrElse { failure ->
                if (signingRequired) throw failure
                null
            }
        val anchor = AuditAnchor(
            lastEntryId = head.entryId,
            lastRecordHash = head.recordHash,
            chainedCount = head.count,
            chainStatus = status,
            anchorDigest = digest,
            signature = signed?.classical?.value,
            keyId = signed?.classical?.keyId ?: signer.keyId,
            signedAt = signedAt,
            mlDsaSignature = signed?.mlDsa?.value,
            mlDsaKeyId = signed?.mlDsa?.keyId,
        )
        anchorRepo.save(anchor)
        log.infof("audit anchor captured: count=%d status=%s signed=%b", head.count, status, signed != null)
        return anchor
    }

    /**
     * Classical signature, plus (format=dual) the ML-DSA-87 signature over the IDENTICAL bytes. The
     * ML-DSA half is verified locally under its trusted public key BEFORE the anchor is persisted
     * (a wrong key behind the alias or a signer fault must never be recorded as evidence); any
     * failure of either half is a failure of the whole signing, never a silent classical-only anchor.
     */
    private fun signBoth(input: ByteArray): SignedAnchor {
        val classical = signer.sign(input)
        val mlDsaSigner = pq.signer ?: return SignedAnchor(classical, null)
        val mlDsa = mlDsaSigner.sign(input)
        check(mlDsa.keyId != classical.keyId) { "ML-DSA and classical anchor keys must differ" }
        val spki = checkNotNull(pq.trust.publicKeyDer(mlDsa.keyId)) {
            "the ML-DSA anchor key that signed is not a trusted verification key"
        }
        check(MlDsa87.verifies(spki, input, mlDsa.value)) {
            "signature_mismatch: the ML-DSA anchor signature does not verify under its key"
        }
        return SignedAnchor(classical, mlDsa)
    }

    private data class SignedAnchor(val classical: AnchorSignature, val mlDsa: AnchorSignature?)

    /**
     * Re-verify every stored anchor. For each: the signature must be valid over the recomputed
     * digest (proving the anchor row itself was not edited) AND the attested head hash must still
     * match the live chain (proving the chain was not rewritten under it).
     */
    suspend fun verifyAnchors(): AnchorVerification {
        val anchors = anchorRepo.all()
        var verified = 0L
        var unsigned = 0L
        var unverifiable = 0L
        var firstBroken: AnchorBreak? = null
        val afterCutover = afterDualCutover(anchors)
        for ((index, a) in anchors.withIndex()) {
            when (val result = verifyAnchor(a, afterCutover[index])) {
                AnchorCheckResult.UNSIGNED -> unsigned++
                AnchorCheckResult.UNVERIFIABLE -> unverifiable++
                AnchorCheckResult.VERIFIED -> verified++
                is AnchorCheckResult.Broken -> {
                    if (firstBroken == null) firstBroken = result.breakage
                }
            }
        }
        val status = when {
            anchors.isEmpty() -> STATUS_NO_ANCHORS
            firstBroken != null -> STATUS_BROKEN
            unsigned > 0 || unverifiable > 0 -> STATUS_UNVERIFIED
            else -> STATUS_INTACT
        }
        return AnchorVerification(
            status = status,
            anchorCount = anchors.size.toLong(),
            verifiedCount = verified,
            unsignedCount = unsigned,
            unverifiableCount = unverifiable,
            firstBroken = firstBroken,
        )
    }

    suspend fun recent(limit: Int): List<AuditAnchor> = anchorRepo.recent(limit.coerceIn(1, MAX_ANCHOR_PAGE))

    /** KMS is the independent key registry; only identifiers attested on anchors are exposed. */
    suspend fun verificationKey(keyId: String): AnchorVerificationKey? {
        if (!anchorRepo.hasKeyId(keyId)) return null
        return signer.verificationKeyPem(keyId)?.let {
            AnchorVerificationKey(keyId = keyId, algorithm = "ECDSA_SHA_256", publicKeyPem = it)
        }
    }

    private suspend fun verifyAnchor(anchor: AuditAnchor, afterCutover: Boolean): AnchorCheckResult {
        val digest = AuditAnchor.digest(
            anchor.lastEntryId,
            anchor.lastRecordHash,
            anchor.chainedCount,
            anchor.chainStatus,
            anchor.signedAt,
        )
        val digestMismatch = digest != anchor.anchorDigest
        val capturedChainNotIntact = anchor.chainStatus != STATUS_INTACT
        val input = digest.toByteArray(Charsets.UTF_8)
        val classicalOk = anchor.signature?.let { signer.verify(input, it, anchor.keyId) }
        val mlDsa = mlDsaVerdict(anchor, input, pq, afterCutover)
        val signatureOk = combined(classicalOk, mlDsa)
        val headMatches = anchor.lastEntryId?.let { auditRepo.recordHashOf(it) } == anchor.lastRecordHash
        val checkpointInvalid = digestMismatch || capturedChainNotIntact
        if (signatureOk == false || !headMatches || checkpointInvalid) {
            return AnchorCheckResult.Broken(
                AnchorBreak(
                    lastEntryId = anchor.lastEntryId,
                    signatureInvalid = signatureOk == false,
                    headHashMismatch = !headMatches,
                    anchorDigestMismatch = digestMismatch,
                    capturedChainNotIntact = capturedChainNotIntact,
                    mlDsaMissing = mlDsa == MlDsaVerdict.MISSING,
                    mlDsaInvalid = mlDsa == MlDsaVerdict.INVALID,
                ),
            )
        }
        return when (signatureOk) {
            true -> AnchorCheckResult.VERIFIED
            null -> if (anchor.signature == null) AnchorCheckResult.UNSIGNED else AnchorCheckResult.UNVERIFIABLE
            false -> error("invalid signature is handled above")
        }
    }

    private companion object {
        const val WORKFLOW_NAME = "audit-anchor-capture"
        val EXPECTED_INTERVAL: Duration = Duration.ofHours(1)
        const val STATUS_INTACT = "INTACT"
        const val STATUS_BROKEN = "BROKEN"
        const val STATUS_UNVERIFIED = "UNVERIFIED"
        const val STATUS_NO_ANCHORS = "NO_ANCHORS"
        const val MAX_ANCHOR_PAGE = 200
    }
}

/**
 * The ML-DSA-87 half of one anchor (ADR-0403 D5). Absent is acceptable only under a classical key
 * NOT marked dual-required: the cutover is decided by the key, never by `signedAt`, which sits in
 * the signed digest and so would be backdatable by whoever breaks the classical scheme.
 */
private fun mlDsaVerdict(anchor: AuditAnchor, input: ByteArray, pq: AnchorPq, afterCutover: Boolean): MlDsaVerdict {
    val sig = anchor.mlDsaSignature
    val kid = anchor.mlDsaKeyId
    if (sig == null && kid == null) {
        // An UNSIGNED anchor is no exception: after the cutover (or under a marked key) a checkpoint
        // with no ML-DSA half is a downgrade whether or not it kept its classical half.
        val required = afterCutover || anchor.keyId in pq.dualRequiredKeyIds
        return if (required) MlDsaVerdict.MISSING else MlDsaVerdict.ABSENT
    }
    // Half a pair, an ML-DSA half with no classical one, or one key used for both: malformed.
    if (sig == null || kid == null || malformedPair(anchor, kid)) return MlDsaVerdict.INVALID
    val spki = runCatching { pq.trust.publicKeyDer(kid) }.getOrElse { return MlDsaVerdict.UNVERIFIABLE }
        // A key id the runtime does not trust is a claim made by the row itself: reject it.
        ?: return MlDsaVerdict.INVALID
    return if (MlDsa87.verifies(spki, input, sig)) MlDsaVerdict.VALID else MlDsaVerdict.INVALID
}

/**
 * ADR-0403 D5 cutover derived from DATA, not config: once the log holds a dual anchor, every anchor
 * after it (later in id order, or attesting a higher chainedCount) must carry a valid ML-DSA half,
 * whatever the operator later reconfigures.
 */
private fun afterDualCutover(anchors: List<AuditAnchor>): List<Boolean> {
    val firstDual = anchors.indexOfFirst { it.mlDsaSignature != null || it.mlDsaKeyId != null }
    if (firstDual < 0) return anchors.map { false }
    val cutoverCount = anchors[firstDual].chainedCount
    return anchors.mapIndexed { index, a -> index > firstDual || a.chainedCount > cutoverCount }
}

private fun malformedPair(anchor: AuditAnchor, mlDsaKeyId: String) =
    anchor.signature == null || mlDsaKeyId == anchor.keyId

/** Dual: either half invalid is invalid; a half this runtime cannot judge is not a pass. */
private fun combined(classicalOk: Boolean?, mlDsa: MlDsaVerdict): Boolean? = when {
    classicalOk == false || mlDsa == MlDsaVerdict.INVALID || mlDsa == MlDsaVerdict.MISSING -> false
    classicalOk == null || mlDsa == MlDsaVerdict.UNVERIFIABLE -> null
    else -> true
}

private enum class MlDsaVerdict { ABSENT, MISSING, VALID, INVALID, UNVERIFIABLE }

private sealed interface AnchorCheckResult {
    data object VERIFIED : AnchorCheckResult
    data object UNSIGNED : AnchorCheckResult
    data object UNVERIFIABLE : AnchorCheckResult
    data class Broken(val breakage: AnchorBreak) : AnchorCheckResult
}

/** Result of re-verifying all stored anchors (see [AuditAnchorService.verifyAnchors]). */
data class AnchorVerification(
    val status: String,
    val anchorCount: Long,
    val verifiedCount: Long,
    /** Anchors stored without a signature (signer was unavailable at capture time). */
    val unsignedCount: Long,
    /** Signed anchors whose historical key is unavailable to the current verifier. */
    val unverifiableCount: Long,
    val firstBroken: AnchorBreak?,
)

/** The first checkpoint whose digest, captured chain status, signature or head failed verification. */
data class AnchorBreak(
    val lastEntryId: UUID?,
    val signatureInvalid: Boolean,
    val headHashMismatch: Boolean,
    val anchorDigestMismatch: Boolean = false,
    val capturedChainNotIntact: Boolean = false,
    /** ADR-0403 D5: the anchor's classical key is marked dual-required but it carries no ML-DSA half. */
    val mlDsaMissing: Boolean = false,
    /** ADR-0403 D5: the ML-DSA half is malformed, untrusted, or does not verify. */
    val mlDsaInvalid: Boolean = false,
)

/** Public material needed to verify KMS-backed anchor signatures independently of the audit database. */
data class AnchorVerificationKey(val keyId: String, val algorithm: String, val publicKeyPem: String)
