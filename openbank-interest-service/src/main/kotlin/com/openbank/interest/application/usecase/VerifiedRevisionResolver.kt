// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.usecase

import com.openbank.interest.application.port.out.CatalogRevisionIrPort
import com.openbank.interest.application.port.out.CatalogRevisionMismatchException
import com.openbank.interest.application.port.out.CatalogRevisionUnavailableException
import com.openbank.interest.application.port.out.RevisionIrCopyPort
import com.openbank.interest.application.port.out.StoredRevisionIr
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.ConsumerIrSignatureVerifier
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.PinnedRevisionLoader
import com.openbank.libs.productrevision.PinnedRevisionUnavailableException
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.productrevision.RevisionLoadOutcome
import com.openbank.libs.productrevision.SignedRevisionCopy
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import com.openbank.libs.security.FieldProtectionException
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jboss.logging.Logger

/**
 * Resolves the product IR of the revision an account is pinned to, and returns it only after the
 * publish-path signature over its canonical hash has verified (ADR-0352 §4). Shared by the shadow
 * comparator and the IR decision path, so both trust exactly the same copy.
 *
 * The copy must be the revision the ACCOUNT is pinned to: same revision id, and the catalog content
 * hash interest recorded when it pinned it (`catalog_interest_rate_snapshots.content_hash`). The
 * immutable local copy is written only once that copy has verified.
 */
class VerifiedRevisionResolver(
    private val copies: RevisionIrCopyPort,
    private val catalog: CatalogRevisionIrPort,
    private val verifier: IrSignatureVerifierPort?,
    meters: MeterRegistry? = null,
) {
    sealed interface Resolution {
        data class Loaded(val revision: ProductRevisionIr) : Resolution
        data class Refused(
            val reason: ShadowNotComparable,
            val retry: Boolean = false,
            val label: String = reason.name,
        ) : Resolution
    }

    /** No source: every load names the exact copy it verifies. */
    private val loader = verifier?.let { PinnedRevisionLoader({ null }, it, meters) }
    private val log = Logger.getLogger(VerifiedRevisionResolver::class.java)

    /** True when a verifier is configured; without one every resolution is VERIFICATION_DISABLED. */
    val verifying: Boolean get() = loader != null

    suspend fun resolve(revisionId: String, pinnedContentHash: String?): Resolution {
        val stored = try {
            localCopy(revisionId)
        } catch (e: CatalogRevisionMismatchException) {
            log.warnf("product IR: %s; copy not stored", e.message)
            return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
        } ?: return Resolution.Refused(ShadowNotComparable.REVISION_UNAVAILABLE, retry = true)
        if (!stored.hasIr) {
            copies.store(stored)
            return Resolution.Refused(ShadowNotComparable.NO_IR)
        }
        val loader = loader ?: return Resolution.Refused(ShadowNotComparable.VERIFICATION_DISABLED)
        val (pin, copy) = pinFor(stored, pinnedContentHash, revisionId)
            ?: return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED, label = "PIN_MISMATCH")
        seedStoredCutover(pin, stored)
        val revision = try {
            // The first load of a revision verifies over HTTP (OpenBao Transit) and blocks; off the event loop.
            // Only the pure loader runs on the IO dispatcher: no reactive session is touched inside it.
            withContext(Dispatchers.IO) { loader.load(pin, copy) }
        } catch (e: PinnedRevisionUnavailableException) {
            return if (e.outcome == RevisionLoadOutcome.VERIFIER_UNAVAILABLE) {
                Resolution.Refused(ShadowNotComparable.VERIFIER_UNAVAILABLE, retry = true)
            } else {
                Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
            }
        } catch (e: FieldProtectionException) {
            // The verifier's OpenBao login throws this; the loader maps only a failed signature check.
            log.warnf("product IR of revision %s: the verifier could not log in: %s", revisionId, e.message)
            return Resolution.Refused(ShadowNotComparable.VERIFIER_UNAVAILABLE, retry = true)
        }
        // Verified, and exactly this copy.
        // Only now may the immutable local copy be written (or must it equal what is there).
        if (copies.store(stored) != stored) return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
        return Resolution.Loaded(revision)
    }

    /**
     * ADR-0403 D5: restores the dual cutover from interest's own store before a revision WITHOUT an ML-DSA half
     * is verified, so neither a restart nor another pod's first dual revision is forgotten.
     */
    private suspend fun seedStoredCutover(pin: RevisionIdentity, stored: StoredRevisionIr) {
        if (verifier !is ConsumerIrSignatureVerifier || stored.mlDsa != null) return
        copies.firstDualRevisionNumber(pin.productCode)?.let { verifier.seedCutover(pin.productCode, it) }
    }

    /** The local copy, or the catalog's answer (stored only once verified); null when the catalog cannot answer. */
    private suspend fun localCopy(revisionId: String): StoredRevisionIr? = copies.find(revisionId) ?: try {
        catalog.fetch(revisionId)
    } catch (e: CatalogRevisionUnavailableException) {
        log.warnf("product IR: revision %s unavailable (%s)", revisionId, e.message)
        null
    }

    private fun pinFor(
        stored: StoredRevisionIr,
        pinnedContentHash: String?,
        revisionId: String,
    ): Pair<RevisionIdentity, SignedRevisionCopy>? {
        val identity = stored.identity ?: return null
        if (identity.revisionId.toString() != revisionId || stored.revisionId != revisionId) return null
        if (pinnedContentHash == null || stored.contentHash != pinnedContentHash) return null
        if (stored.revisionHash != identity.revisionHash) return null
        val json = stored.irJson ?: return null
        val signature = stored.signature ?: return null
        return identity to SignedRevisionCopy(json, identity, signature, stored.mlDsa)
    }
}
