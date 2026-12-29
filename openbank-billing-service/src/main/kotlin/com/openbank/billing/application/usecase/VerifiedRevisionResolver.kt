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
import com.openbank.libs.security.FieldProtectionException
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
        val expected = input.expectedRevision ?: return unpinnedIr(input)
        val pin = capturedPin(input) ?: return Resolution.Refused(ShadowNotComparable.INPUT_UNKNOWN)
        val stored = try {
            localCopy(expected)
        } catch (e: CatalogRevisionMismatchException) {
            log.warnf("product IR: %s; copy not stored", e.message)
            return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
        } ?: return Resolution.Refused(ShadowNotComparable.REVISION_UNAVAILABLE, retry = true)
        if (!stored.hasIr) {
            // The frozen pin names an irVersion and a signed hash: the assessment SAW IR. A "no IR" answer now
            // contradicts it (a catalog fault or a tampered answer) and must never become a final skip that
            // withholds fees: a verification failure, retried. Final NO_IR comes only from [unpinnedIr].
            log.warnf("product IR: catalog reports no IR for IR-pinned revision %s; refused", expected.revisionId)
            return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED, retry = true)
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
        } catch (e: FieldProtectionException) {
            // The verifier's OpenBao login throws this; the loader maps only a failed signature check.
            log.warnf("product IR of revision %s: the verifier could not log in: %s", expected.revisionId, e.message)
            return Resolution.Refused(ShadowNotComparable.VERIFIER_UNAVAILABLE, retry = true)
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

    /**
     * No IR identity was frozen. Final NO_IR only when the assessment's own terms read showed the pinned
     * revision has no IR AND no local copy of it says otherwise; an IR whose identity was unreadable stays
     * INPUT_UNKNOWN, and a local copy holding IR contradicts the terms read (verification failure, retried).
     */
    private suspend fun unpinnedIr(input: ProductShadowInput): Resolution {
        if (!input.pinnedWithoutIr) return Resolution.Refused(ShadowNotComparable.INPUT_UNKNOWN)
        val revisionId = input.productRevisionId
        if (copies.find(revisionId)?.hasIr == true) {
            return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED, retry = true)
        }
        // Confirm with the catalog's copy of THIS revision id before the skip becomes final.
        val fetched = try {
            catalog.fetch(revisionId)
        } catch (e: CatalogRevisionMismatchException) {
            log.warnf("product IR: %s; no-IR pin not confirmed", e.message)
            return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED, retry = true)
        } catch (e: CatalogRevisionUnavailableException) {
            log.warnf("product IR: revision %s unavailable (%s)", revisionId, e.message)
            return Resolution.Refused(ShadowNotComparable.REVISION_UNAVAILABLE, retry = true)
        }
        if (fetched.revisionId != revisionId || fetched.hasIr) {
            return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED, retry = true)
        }
        copies.store(fetched)
        return Resolution.Refused(ShadowNotComparable.NO_IR)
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
