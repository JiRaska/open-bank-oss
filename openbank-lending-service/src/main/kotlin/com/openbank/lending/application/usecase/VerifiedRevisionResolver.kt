// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.CatalogRevisionIrPort
import com.openbank.lending.application.port.out.CatalogRevisionMismatchException
import com.openbank.lending.application.port.out.CatalogRevisionUnavailableException
import com.openbank.lending.application.port.out.RevisionIrCopyPort
import com.openbank.lending.application.port.out.SignedRevisionIr
import com.openbank.lending.domain.model.ProductIrIdentity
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
 * Resolves the product IR a loan is pinned to, and returns it only after the publish-path signature over it
 * has verified (ADR-0352 §4). The copy must carry exactly the identity recorded at origination; the
 * immutable local copy is written only once it has verified.
 */
class VerifiedRevisionResolver(
    private val copies: RevisionIrCopyPort,
    private val catalog: CatalogRevisionIrPort,
    private val verifier: IrSignatureVerifierPort?,
    meters: MeterRegistry? = null,
) {
    sealed interface Resolution {
        data class Loaded(val revision: ProductRevisionIr) : Resolution
        data class Refused(val reason: ShadowNotComparable, val retry: Boolean = false) : Resolution
    }

    /** No source: every load names the exact copy it verifies. */
    private val loader = verifier?.let { PinnedRevisionLoader({ null }, it, meters) }
    private val log = Logger.getLogger(VerifiedRevisionResolver::class.java)

    suspend fun resolve(pinned: ProductIrIdentity): Resolution {
        val loader = loader ?: return Resolution.Refused(ShadowNotComparable.VERIFICATION_DISABLED)
        val copy = try {
            copies.find(pinned.revisionId) ?: catalog.fetch(pinned.revisionId)
        } catch (e: CatalogRevisionMismatchException) {
            log.warnf("product IR of revision %s: %s", pinned.revisionId, e.message)
            return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
        } catch (e: CatalogRevisionUnavailableException) {
            log.warnf("product IR of revision %s unavailable: %s", pinned.revisionId, e.message)
            return Resolution.Refused(ShadowNotComparable.REVISION_UNAVAILABLE, retry = true)
        }
        val pin = pinned.toRevisionIdentity()
        if (copy.identity != pin) {
            log.warnf("product IR of revision %s is not the one the loan is pinned to", pinned.revisionId)
            return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
        }
        seedStoredCutover(copy)
        val revision = try {
            // The first load verifies over HTTP (OpenBao Transit) and blocks, so it runs off the event loop.
            // Only the loader does: no reactive session is touched in there.
            withContext(Dispatchers.IO) {
                loader.load(pin, SignedRevisionCopy(copy.irJson, copy.identity, copy.signature, copy.mlDsa))
            }
        } catch (e: PinnedRevisionUnavailableException) {
            log.warnf("product IR of revision %s not verified: %s", pinned.revisionId, e.outcome)
            return if (e.outcome == RevisionLoadOutcome.VERIFIER_UNAVAILABLE) {
                Resolution.Refused(ShadowNotComparable.VERIFIER_UNAVAILABLE, retry = true)
            } else {
                Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
            }
        } catch (e: FieldProtectionException) {
            // The verifier's OpenBao login throws this, and the loader maps only a failed signature check.
            log.warnf("product IR of revision %s: the verifier could not log in: %s", pinned.revisionId, e.message)
            return Resolution.Refused(ShadowNotComparable.VERIFIER_UNAVAILABLE, retry = true)
        }
        if (copies.store(copy) != copy) return Resolution.Refused(ShadowNotComparable.VERIFICATION_FAILED)
        return Resolution.Loaded(revision)
    }

    /**
     * ADR-0403 D5: restores the dual cutover from lending's own store before a revision WITHOUT an ML-DSA half
     * is verified, so neither a restart nor another pod's first dual revision is forgotten.
     */
    private suspend fun seedStoredCutover(copy: SignedRevisionIr) {
        if (verifier !is ConsumerIrSignatureVerifier || copy.mlDsa != null) return
        val product = copy.identity.productCode
        copies.firstDualRevisionNumber(product)?.let { verifier.seedCutover(product, it) }
    }

    private fun ProductIrIdentity.toRevisionIdentity() =
        RevisionIdentity(productCode, revisionId, revisionNumber, irVersion, revisionHash)
}
