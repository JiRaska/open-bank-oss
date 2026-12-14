// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.application.usecase

import com.openbank.cardprocessing.application.port.out.CardProcessingMetricsPort
import com.openbank.cardprocessing.application.port.out.ClearingPostingRepository
import com.openbank.cardprocessing.application.port.out.LedgerPostingPort
import com.openbank.cardprocessing.application.port.out.PostingOutcome
import com.openbank.cardprocessing.application.port.out.PostingResult
import com.openbank.cardprocessing.application.port.out.PostingStatus
import com.openbank.cardprocessing.application.port.out.RecordedClearing
import com.openbank.cardprocessing.domain.model.CardAuthorization
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * One attempt to post a clearing to the ledger, and the record of how it went (V5, #13228).
 *
 * Used by BOTH the inline attempt right after the clearing commits and the re-driver, so the two
 * cannot disagree about what an outcome means. The ledger idempotency key is derived from the
 * authorisation and the clearing key by the adapter, so every attempt - inline, re-driven, twice -
 * presents the same key and transaction-service books the debit once.
 *
 * Recording is best-effort by construction: this runs after the clearing committed and must never
 * undo it. If the record itself cannot be written the row keeps its previous state (PENDING with an
 * elapsed backoff for a fresh clearing) and the re-driver simply finds it again.
 */
@ApplicationScoped
class ClearingLedgerPoster(
    private val ledger: LedgerPostingPort,
    private val postings: ClearingPostingRepository,
    private val metrics: CardProcessingMetricsPort,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.card-processing.posting-backoff-seconds", defaultValue = "60")
    private val backoffSeconds: Long,
    @ConfigProperty(name = "openbank.card-processing.posting-backoff-max-seconds", defaultValue = "3600")
    private val backoffMaxSeconds: Long,
    @ConfigProperty(name = "openbank.card-processing.posting-first-grace-seconds", defaultValue = "60")
    private val firstGraceSeconds: Long,
) {
    private val log = Logger.getLogger(ClearingLedgerPoster::class.java)

    /** Room for the inline attempt before the re-driver may claim a fresh clearing. */
    fun firstAttemptAt(appliedAt: Instant): Instant = appliedAt.plusSeconds(firstGraceSeconds)

    /**
     * [claimToken] is the token this attempt holds: the one stamped when the row was written (inline
     * attempt) or the re-driver's claim. The outcome is recorded only while the row still carries it,
     * so a slow attempt that was superseded can neither overwrite a newer result nor count.
     */
    suspend fun post(authorization: CardAuthorization, clearing: RecordedClearing, claimToken: UUID): PostingResult =
        postAndRecord(authorization, clearing, claimToken).result

    internal enum class RecordOutcome { APPLIED, STALE, FAILED, SKIPPED }

    internal data class RecordedPosting(val result: PostingResult, val record: RecordOutcome)

    internal suspend fun postAndRecord(
        authorization: CardAuthorization,
        clearing: RecordedClearing,
        claimToken: UUID,
    ): RecordedPosting {
        val result = ledger.postClearedSpend(authorization, clearing.amountMinorUnits, clearing.idempotencyKey)
        metrics.ledgerPosting(result.outcome)
        if (result.outcome == PostingOutcome.FAILED || result.outcome == PostingOutcome.UNKNOWN) {
            log.errorf(
                "ledger posting %s for clearing %s - the clearing is recorded, the books may not be",
                result.outcome,
                clearing.id,
            )
        }
        val record = if (result.outcome == PostingOutcome.SKIPPED_DISABLED) {
            // A switched-off adapter did not attempt anything: no attempt is counted, but the row is pushed
            // out by the backoff ceiling so it is not re-selected every lease period.
            defer(clearing, claimToken)
            RecordOutcome.SKIPPED
        } else {
            record(clearing, claimToken, result)
        }
        return RecordedPosting(result, record)
    }

    /** A re-driver attempt that failed before the ledger was reached: it still counts, so it reaches the cap. */
    suspend fun recordFailure(clearing: RecordedClearing, claimToken: UUID, diagnostic: PostingDiagnostic) {
        record(clearing, claimToken, PostingResult(PostingOutcome.FAILED, null, null), diagnostic)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun defer(clearing: RecordedClearing, claimToken: UUID) {
        try {
            postings.deferWithoutAttempt(clearing.id, claimToken, Instant.now(clock).plusSeconds(backoffMaxSeconds))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.errorf(
                "could not defer clearing %s while posting is disabled (failureType=%s)",
                clearing.id,
                e.javaClass.simpleName,
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun record(
        clearing: RecordedClearing,
        claimToken: UUID,
        result: PostingResult,
        diagnostic: PostingDiagnostic? = null,
    ): RecordOutcome {
        val now = Instant.now(clock)
        val status = when (result.outcome) {
            PostingOutcome.POSTED -> PostingStatus.POSTED
            PostingOutcome.UNKNOWN -> PostingStatus.UNKNOWN
            else -> PostingStatus.FAILED
        }
        val error = when (status) {
            PostingStatus.POSTED -> null
            PostingStatus.UNKNOWN -> PostingDiagnostic.COMPLETION_UNPROVEN.name
            else -> (diagnostic ?: PostingDiagnostic.POSTING_FAILED).name
        }
        val next = if (status == PostingStatus.POSTED) null else now.plus(backoff(clearing.postingAttempts + 1))
        return try {
            val applied =
                postings.recordAttempt(clearing.id, claimToken, status, result.transactionId, error, now, next)
            if (!applied) {
                // The attempt no longer counts: a newer claim superseded it, or the debit is already booked.
                log.warnf(
                    "posting outcome %s of clearing %s was not applied (superseded or already POSTED)",
                    status,
                    clearing.id,
                )
                RecordOutcome.STALE
            } else {
                RecordOutcome.APPLIED
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // observed-by: the unposted gauge and the re-driver - the row keeps its previous state.
            log.errorf(
                "could not record the %s posting state of clearing %s (failureType=%s)",
                status,
                clearing.id,
                e.javaClass.simpleName,
            )
            RecordOutcome.FAILED
        }
    }

    /** Exponential: base * 2^(attempt-1), capped. */
    internal fun backoff(attempt: Int): Duration {
        val exponent = (attempt - 1).coerceIn(0, MAX_DOUBLINGS)
        return Duration.ofSeconds((backoffSeconds shl exponent).coerceAtMost(backoffMaxSeconds))
    }

    private companion object {
        /** Beyond this the shift overflows long before the cap matters. */
        const val MAX_DOUBLINGS = 20
    }
}

/** Controlled diagnostics only: upstream bodies, raw keys and exception text must not become stored errors. */
enum class PostingDiagnostic { POSTING_FAILED, COMPLETION_UNPROVEN, AUTHORISATION_NOT_FOUND, REDRIVE_FAILED }
