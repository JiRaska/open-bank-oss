// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.application.usecase

import com.openbank.cardprocessing.application.port.out.CardAuthorizationRepository
import com.openbank.cardprocessing.application.port.out.ClearingPostingRepository
import com.openbank.cardprocessing.application.port.out.PostingBacklog
import com.openbank.cardprocessing.application.port.out.PostingOutcome
import com.openbank.cardprocessing.application.port.out.RecordedClearing
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Instant

/** What one re-drive tick did. [skippedDisabled] rows were not attempted: the adapter is switched off. */
data class RedriveResult(
    val posted: Int = 0,
    val failed: Int = 0,
    val unknown: Int = 0,
    val skippedDisabled: Int = 0,
    val stale: Int = 0,
    val recordFailed: Int = 0,
) {
    val attempted: Int get() = posted + failed + unknown + stale + recordFailed
}

/**
 * Posts the clearings whose ledger posting is still owed (V5, #13228): PENDING (the inline attempt
 * never recorded an outcome), FAILED and UNKNOWN.
 *
 * Every attempt presents the SAME ledger idempotency key as the first one (the adapter derives it
 * from the authorisation and the clearing key). A claim token fences recorded outcomes, not remote
 * calls: a slow HTTP request can overlap a later attempt after its lease expires. Transaction-service
 * V22 supplies the provider-wide, race-safe key registry (#13231); verify that migration before
 * deploying the re-driver image. Each attempt claims the row with a fresh token, and records its
 * outcome only while the row still carries that token and is not POSTED.
 *
 * One bad row never stops the batch: an exception, or an authorisation that cannot be found, is
 * recorded as a counted FAILED attempt, so such a row reaches the ceiling and the alert instead of
 * being re-selected for ever. After [maxAttempts] a row is no longer picked up - it is NOT dropped.
 */
@ApplicationScoped
class LedgerPostingRedriver(
    private val postings: ClearingPostingRepository,
    private val repository: CardAuthorizationRepository,
    private val poster: ClearingLedgerPoster,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.card-processing.posting-max-attempts", defaultValue = "12")
    val maxAttempts: Int,
    @ConfigProperty(name = "openbank.card-processing.posting-redrive-batch", defaultValue = "50")
    private val batchSize: Int,
    @ConfigProperty(name = "openbank.card-processing.posting-lease-seconds", defaultValue = "300")
    private val leaseSeconds: Long,
) {
    private val log = Logger.getLogger(LedgerPostingRedriver::class.java)

    /** Re-drives one batch. */
    suspend fun redriveDue(): RedriveResult {
        val batch = redriveBatch()
        batch.failure?.let { throw it }
        return batch.result
    }

    internal data class RedriveBatch(val result: RedriveResult, val failure: Exception? = null)

    @Suppress("TooGenericExceptionCaught") // Preserve completed outcomes before propagating a batch failure.
    internal suspend fun redriveBatch(): RedriveBatch {
        var posted = 0
        var failed = 0
        var unknown = 0
        var skipped = 0
        var stale = 0
        var recordFailed = 0
        var batchFailure: Exception? = null
        try {
            val now = Instant.now(clock)
            for (clearing in postings.findDue(now, maxAttempts, batchSize)) {
                when (redrive(clearing, now)) {
                    AttemptOutcome.POSTED -> posted++
                    AttemptOutcome.FAILED -> failed++
                    AttemptOutcome.UNKNOWN -> unknown++
                    AttemptOutcome.SKIPPED_DISABLED -> skipped++
                    AttemptOutcome.STALE -> stale++
                    AttemptOutcome.RECORD_FAILED -> recordFailed++
                    null -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            batchFailure = failure
        }
        return RedriveBatch(RedriveResult(posted, failed, unknown, skipped, stale, recordFailed), batchFailure)
    }

    private enum class AttemptOutcome { POSTED, FAILED, UNKNOWN, SKIPPED_DISABLED, STALE, RECORD_FAILED }

    /** The outcome of the attempt, or `null` when the row was not ours to attempt. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun redrive(clearing: RecordedClearing, now: Instant): AttemptOutcome? {
        val token = postings.claim(clearing.id, now, now.plusSeconds(leaseSeconds), maxAttempts) ?: return null
        return try {
            val authorization = repository.findById(clearing.authorizationId)
            if (authorization == null) {
                log.errorf("clearing %s has no authorisation %s", clearing.id, clearing.authorizationId)
                poster.recordFailure(clearing, token, PostingDiagnostic.AUTHORISATION_NOT_FOUND)
                AttemptOutcome.FAILED
            } else {
                attemptOutcome(poster.postAndRecord(authorization, clearing, token))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.errorf("re-driving clearing %s failed (failureType=%s)", clearing.id, e.javaClass.simpleName)
            poster.recordFailure(clearing, token, PostingDiagnostic.REDRIVE_FAILED)
            AttemptOutcome.FAILED
        }
    }

    private fun attemptOutcome(posting: ClearingLedgerPoster.RecordedPosting): AttemptOutcome = when (posting.record) {
        ClearingLedgerPoster.RecordOutcome.SKIPPED -> AttemptOutcome.SKIPPED_DISABLED
        ClearingLedgerPoster.RecordOutcome.STALE -> AttemptOutcome.STALE
        ClearingLedgerPoster.RecordOutcome.FAILED -> AttemptOutcome.RECORD_FAILED
        ClearingLedgerPoster.RecordOutcome.APPLIED -> when (posting.result.outcome) {
            PostingOutcome.POSTED -> AttemptOutcome.POSTED
            PostingOutcome.FAILED -> AttemptOutcome.FAILED
            PostingOutcome.UNKNOWN -> AttemptOutcome.UNKNOWN
            PostingOutcome.SKIPPED_DISABLED -> AttemptOutcome.SKIPPED_DISABLED
        }
    }

    suspend fun backlog(): PostingBacklog = postings.backlog(maxAttempts)
}
