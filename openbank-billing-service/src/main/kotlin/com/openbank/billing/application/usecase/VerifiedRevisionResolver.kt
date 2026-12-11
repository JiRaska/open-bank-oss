// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.application.usecase

import com.openbank.billing.application.port.out.CatalogRevisionIrPort
import com.openbank.billing.application.port.out.CatalogRevisionMismatchException
import com.openbank.billing.application.port.out.CatalogRevisionUnavailableException
import com.openbank.billing.application.port.out.RevisionIrCopyPort
import com.openbank.billing.application.port.out.StoredRevisionIr
import com.openbank.billing.domain.ProductShadowInput
import com.openbank.billing.domain.ShadowRevisionIdentity
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.PinnedRevisionLoader
import com.openbank.libs.productrevision.PinnedRevisionUnavailableException
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.productrevision.RevisionLoadOutcome
import com.openbank.libs.productrevision.SignedRevisionCopy
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves the product IR an assessment was pinned to, and returns it only after the publish-path
 * signature over its canonical hash has verified (ADR-0352 §4). Shared by the shadow comparator and the
 * IR decision path, so both trust exactly the same copy: billing's own immutable copy, fetched from the
 * catalog on first sight, checked against the identity frozen with the assessment.
 *
 * Every refusal names its [ShadowNotComparable] reason and whether retrying can help; nothing here
 * falls back to an unverified copy.
 */
class VerifiedRevisionResolver(
    private val copies: RevisionIrCopyPort,
    private val catalog: CatalogRevisionIrPort,
    verifier: IrSignatureVerifierPort?,
    meters: io.micrometer.core.instrument.MeterRegistry? = null,
) {
    sealed interface Resolution {
        data class Loaded(val revision: ProductRevisionIr) : Resolution
        data class Refused(val reason: ShadowNotComparable, val retry: Boolean = false) : Resolution
    }

    /** The loader's source: copies this service has read from its own table, by hash. */
    private val verifiedSource = ConcurrentHashMap<RevisionIdentity, SignedRevisionCopy>()
    private val loader = verifier?.let { PinnedRevisionLoader({ hash -> verifiedSource[hash] }, it, meters) }
    private val log = org.jboss.logging.Logger.getLogger(VerifiedRevisionResolver::class.java)

    /** True when a verifier is configured; without one every resolution is VERIFICATION_DISABLED. */
    val verifying: Boolean get() = loader != null

    suspend fun resolve(input: ProductShadowInput): Resolution {
        val expected = input.expectedRevision ?: return Resolution.Refused(ShadowNotComparable.INPUT_UNKNOWN)
        val pin = capturedPin(input) ?: return Resolution.Refused(ShadowNotComparable.INPUT_UNKNOWN)
        val stored = try {
            localCopy(expected)
        } catch (e: CatalogRevisionMismatchException) {
            log.warnf("product IR: %s; copy not stored", e.message)
            return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
        } ?: return Resolution.Refused(ShadowNotComparable.REVISION_UNAVAILABLE, retry = true)
        if (!stored.hasIr) {
            // A "no IR" answer is persisted as a FINAL skip, so it must be about the pinned revision. The catalog
            // returns a no-IR copy WITHOUT an identity (there is no behaviour to derive one from), so the id is
            // what can be checked; the parser already refuses a body naming another revision. A copy that does
            // carry an identity must carry exactly the frozen one. Anything else would permanently withhold
            // fees on a faulty or tampered answer: a verification failure, retried.
            val identityMismatch = stored.identity != null && stored.identity != expected
            if (stored.revisionId != expected.revisionId || identityMismatch) {
                log.warnf("product IR: catalog reports no IR for pinned revision %s; refused", expected.revisionId)
                return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED, retry = true)
            }
            copies.store(stored)
            return Resolution.Refused(ShadowNotComparable.NO_IR)
        }
        val loader = loader ?: return Resolution.Refused(ShadowNotComparable.VERIFICATION_DISABLED)
        if (!trustedCopy(stored, expected)) return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
        val revision = try {
            // The first load of a revision verifies over HTTP (OpenBao Transit) and blocks; off the event loop.
            // Only the pure loader runs on the IO dispatcher: no reactive session is touched inside it.
            withContext(Dispatchers.IO) { loader.load(pin) }
        } catch (e: PinnedRevisionUnavailableException) {
            return if (e.outcome == RevisionLoadOutcome.VERIFIER_UNAVAILABLE) {
                Resolution.Refused(ShadowNotComparable.VERIFIER_UNAVAILABLE, retry = true)
            } else {
                Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
            }
        }
        // Verify the full signed pin before inserting or enriching an immutable local copy.
        if (copies.store(stored) != stored) return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
        return Resolution.Loaded(revision)
    }

    /** Billing's local copy, fetched from the catalog and stored on first sight; null when the catalog cannot answer. */
    private suspend fun localCopy(expected: ShadowRevisionIdentity): StoredRevisionIr? = try {
        val existing = copies.find(expected.revisionId)
        if (existing != null && existing.identity != null) return existing
        val fetched = catalog.fetch(expected.revisionId)
        if (fetched.hasIr && fetched.identity != expected) {
            throw CatalogRevisionMismatchException("catalog identity differs from the frozen assessment pin")
        }
        fetched
    } catch (e: CatalogRevisionUnavailableException) {
        // Counted as revision_unavailable by the caller; the cause is named, never the payload.
        log.warnf("product IR: revision %s unavailable (%s)", expected.revisionId, e.message)
        null
    }

    /** Only an independently captured complete pin can authorize using the IR. */
    private fun capturedPin(input: ProductShadowInput): RevisionIdentity? {
        val expected = input.expectedRevision ?: return null
        if (expected.revisionId != input.productRevisionId) return null
        return runCatching { expected.pin() }.getOrNull()
    }

    private fun trustedCopy(stored: StoredRevisionIr, expected: ShadowRevisionIdentity): Boolean {
        if (stored.identity != expected ||
            stored.revisionId != expected.revisionId ||
            stored.revisionHash != expected.revisionHash
        ) {
            return false
        }
        val json = stored.irJson ?: return false
        val signature = stored.signature ?: return false
        verifiedSource.putIfAbsent(expected.pin(), SignedRevisionCopy(json, expected.pin(), signature))
        return true
    }

    private fun ShadowRevisionIdentity.pin() = RevisionIdentity(
        productCode,
        UUID.fromString(revisionId),
        revisionNumber,
        irVersion,
        revisionHash,
    )
}
