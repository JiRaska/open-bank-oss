// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

@file:Suppress("MagicNumber")

package com.openbank.legalprocess.reply

import com.openbank.legalprocess.isds.DeliveryAssessor
import com.openbank.legalprocess.isds.IsdsCallException
import com.openbank.legalprocess.isds.IsdsCreateMessage
import com.openbank.legalprocess.isds.IsdsDeliveryInfoParser
import com.openbank.legalprocess.isds.IsdsOutbound
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.PRAGUE
import com.openbank.legalprocess.review.IsdsEnvelopeExtraction
import com.openbank.legalprocess.worm.EvidenceBackend
import com.openbank.legalprocess.worm.EvidenceKind
import com.openbank.legalprocess.worm.EvidenceObjectStore
import org.jboss.logging.Logger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/** Timing of the send loop. retryAfter must exceed the ISDS request timeout plus listing lag. */
data class ReplySendTiming(
    val leaseTtl: Duration = Duration.ofMinutes(5),
    val retryAfter: Duration = Duration.ofMinutes(10),
    val maxAttempts: Int = 8,
    /** Clock skew allowance around the first attempt when searching ISDS for a lost send. */
    val reconcileSkew: Duration = Duration.ofMinutes(5),
    val deliveryRecheck: Duration = Duration.ofHours(6),
) {
    init {
        require(retryAfter > leaseTtl) { "retryAfter must exceed the lease TTL" }
    }
}

/**
 * Sends approved replies exactly once.
 *
 * 1. Claim one outbox row with a lease (short UPDATE, SKIP LOCKED); no connection is held after.
 * 2. If any earlier attempt STARTED, ask ISDS whether a message with this reply's dmSenderIdent
 *    already left; if so record that dmID (RECOVERED) and stop. Never send blind after an
 *    attempt whose outcome is unknown.
 * 3. Store the exact request bytes as WORM evidence, record STARTED under the lease, then call
 *    CreateMessage and record the returned dmID.
 *
 * A crash anywhere leaves either no STARTED row (nothing left; resend is safe) or a STARTED row
 * (step 2 resolves it before any resend).
 */
@Suppress("LongParameterList")
internal class ReplySendWorker(
    private val outbox: PostgresReplyOutbox,
    private val isds: IsdsOutbound,
    private val evidence: EvidenceObjectStore,
    private val backend: EvidenceBackend,
    private val verifier: IsdsSignatureVerifier,
    private val metrics: ReplyMetrics,
    private val retentionYears: Int,
    private val retentionPolicy: String,
    private val timing: ReplySendTiming = ReplySendTiming(),
    private val clock: () -> Instant = Instant::now,
) {
    /** Sends up to [limit] due replies. Returns how many claims were processed. */
    fun drain(limit: Int): Int {
        var processed = 0
        while (processed < limit) {
            val claim = outbox.claim(timing.leaseTtl, timing.retryAfter) ?: break
            processed++
            sendOne(claim)
        }
        return processed
    }

    @Suppress("ReturnCount")
    internal fun sendOne(claim: ReplyClaim) {
        try {
            val payload = outbox.payload(claim.replyId)
            val first = payload.firstStartedAt
            val last = payload.lastStartedAt
            if (first != null && last != null) {
                // ISDS can only have accepted a copy while some attempt held its lease. A truncated
                // or ambiguous scan throws PROTOCOL: the row is retried and finally parked FAILED
                // for an operator, never resent on a guess.
                val found = isds.sentMessageBySenderIdent(
                    first.minus(timing.reconcileSkew),
                    last.plus(timing.leaseTtl).plus(timing.reconcileSkew),
                    payload.message.senderIdent,
                )
                if (found != null) {
                    record(claim, found, recovered = true)
                    return
                }
                outbox.recordNotFound(claim)
            }
            val request = IsdsCreateMessage.request(payload.message)
            val stored = evidence.put("replies/${claim.replyId}/request.xml", request, retainUntil(clock()))
            outbox.indexEvidence(stored, EvidenceKind.REPLY_REQUEST, retentionPolicy, backend)
            if (!outbox.startAttempt(claim, stored.sha256)) {
                metrics.sent("lease_lost")
                return
            }
            record(claim, isds.createMessage(request), recovered = false)
        } catch (failure: IsdsCallException) {
            LOG.warnf("Legal reply send failed: kind=%s attempt=%d", failure.kind, claim.attempt)
            metrics.failure(failure.kind.name)
            outbox.recordFailure(
                claim,
                failure.kind.name,
                timing.retryAfter.multipliedBy(claim.attempt.toLong()),
                timing.maxAttempts,
            )
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            // Not an ISDS answer (database, evidence store, a bug): park the row for an operator.
            // A re-armed row still reconciles with ISDS before any resend.
            LOG.errorf(
                "Legal reply send failed internally: type=%s attempt=%d",
                failure.javaClass.simpleName,
                claim.attempt,
            )
            metrics.failure(INTERNAL)
            runCatching { outbox.recordFailure(claim, INTERNAL, timing.retryAfter, maxAttempts = 0) }
                .onFailure {
                    LOG.errorf("Could not park legal reply after internal failure: %s", it.javaClass.simpleName)
                }
        }
    }

    private fun record(claim: ReplyClaim, messageId: String, recovered: Boolean) {
        when (outbox.recordSent(claim, messageId, recovered)) {
            SentOutcome.RECORDED -> metrics.sent(if (recovered) "recovered" else "accepted")
            SentOutcome.ALREADY_RECORDED -> Unit
            SentOutcome.DUPLICATE -> {
                LOG.errorf("Legal reply has two ISDS messages: attempt=%d", claim.attempt)
                metrics.sent("duplicate")
            }
        }
    }

    /**
     * Settles replies whose outbox row is parked FAILED (#18747). Before declaring a send failed,
     * any reply that ever STARTED an attempt is looked up in ISDS by its dmSenderIdent: a copy
     * ISDS accepted is recorded as RECOVERED and the reply becomes SENT, never SEND_FAILED. A
     * scan that cannot answer leaves the reply APPROVED for the next run.
     */
    fun settleParked(limit: Int): Int {
        val parked = outbox.parkedApproved(limit)
        parked.forEach { claim ->
            try {
                val payload = outbox.payload(claim.replyId)
                val first = payload.firstStartedAt
                val last = payload.lastStartedAt
                val found = if (first != null && last != null) {
                    isds.sentMessageBySenderIdent(
                        first.minus(timing.reconcileSkew),
                        last.plus(timing.leaseTtl).plus(timing.reconcileSkew),
                        payload.message.senderIdent,
                    )
                } else {
                    null
                }
                if (found != null) {
                    record(claim, found, recovered = true)
                } else if (outbox.markSendFailed(claim.replyId)) {
                    LOG.errorf("Legal reply send failed terminally: attempts=%d", claim.attempt)
                    metrics.sendFailed()
                }
            } catch (failure: IsdsCallException) {
                LOG.warnf("Legal reply settlement scan failed: kind=%s", failure.kind)
                metrics.failure(failure.kind.name)
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                // One bad parked reply (a failed hash check, a race with another pod) must not stop
                // the others, nor the archive and delivery work that follows in the same pass. Type
                // only: reply ids stay out of logs (tipping-off), as everywhere in this service.
                LOG.errorf("Legal reply settlement failed internally: type=%s", failure.javaClass.simpleName)
                metrics.failure(INTERNAL)
            }
        }
        return parked.size
    }

    /** The 15-minute pass: settle parked replies, archive signed copies, track delivery. */
    fun followUp(limit: Int) {
        settleParked(limit)
        archiveSent(limit)
        trackDelivery(limit)
    }

    /**
     * Archives the signed sent message (ZFO) and the inbound original it answers into WORM
     * storage. Retry-safe: every write is idempotent by key and digest.
     */
    fun archiveSent(limit: Int): Int {
        val due = outbox.sentWithoutSignedCopy(limit)
        due.forEach { sent ->
            try {
                val retain = retainUntil(sent.sentAt)
                val inbound = outbox.inboundOriginal(sent.receiptId)
                val inboundStored = evidence.put("inbound/${sent.receiptId}/message.zfo", inbound, retain)
                outbox.indexEvidence(inboundStored, EvidenceKind.INBOUND_MESSAGE, retentionPolicy, backend)
                val signed = isds.signedSentMessage(sent.isdsMessageId)
                val content = verifier.verify(signed).content
                if (content != null && IsdsEnvelopeExtraction.messageId(content) == sent.isdsMessageId) {
                    val stored = evidence.put("replies/${sent.replyId}/sent.zfo", signed, retain)
                    outbox.indexEvidence(stored, EvidenceKind.REPLY_SIGNED_MESSAGE, retentionPolicy, backend)
                    outbox.recordSignedCopy(sent.replyId, stored)
                } else {
                    // Kept as evidence of what ISDS returned, but never recorded as THE signed copy:
                    // signed_message_key stays NULL and the next run fetches again.
                    val key = "replies/${sent.replyId}/sent-unverified-${sha256Hex(signed).take(DIGEST_KEY_CHARS)}.zfo"
                    val stored = evidence.put(key, signed, retain)
                    outbox.indexEvidence(stored, EvidenceKind.REPLY_SIGNED_MESSAGE, retentionPolicy, backend)
                    LOG.warn("Legal reply signed sent message failed verification or names another message")
                    metrics.failure("EVIDENCE")
                }
            } catch (failure: IsdsCallException) {
                LOG.warnf("Legal reply evidence download failed: kind=%s", failure.kind)
                metrics.failure(failure.kind.name)
            }
        }
        return due.size
    }

    /** Fetches the signed delivery info (dodejka / doručenka) of sent replies and appends it. */
    fun trackDelivery(limit: Int): Int {
        val due = outbox.deliveryDue(limit)
        due.forEach { sent ->
            try {
                val bytes = isds.deliveryInfo(sent.isdsMessageId)
                val verification = verifier.verify(bytes)
                val info = verification.content?.let { IsdsDeliveryInfoParser.parse(it, sent.isdsMessageId) }
                val assessment = info?.let(DeliveryAssessor::assess)
                val digest = sha256Hex(bytes)
                val stored = evidence.put(
                    "replies/${sent.replyId}/delivery-${digest.take(DIGEST_KEY_CHARS)}.zfo",
                    bytes,
                    retainUntil(sent.sentAt),
                )
                outbox.indexEvidence(stored, EvidenceKind.REPLY_DELIVERY_INFO, retentionPolicy, backend)
                outbox.appendDelivery(
                    sent.replyId,
                    stored,
                    verification.verified && info != null,
                    info,
                    assessment,
                    timing.deliveryRecheck,
                )
            } catch (failure: IsdsCallException) {
                LOG.warnf("Legal reply delivery check failed: kind=%s", failure.kind)
                metrics.failure(failure.kind.name)
            }
        }
        return due.size
    }

    private fun retainUntil(from: Instant): LocalDate =
        from.atZone(PRAGUE).toLocalDate().plusYears(retentionYears.toLong())

    private companion object {
        val LOG: Logger = Logger.getLogger(ReplySendWorker::class.java)
        const val DIGEST_KEY_CHARS = 16
        const val INTERNAL = "INTERNAL"
    }
}
