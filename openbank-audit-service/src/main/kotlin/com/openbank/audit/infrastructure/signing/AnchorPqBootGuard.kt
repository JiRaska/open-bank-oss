// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.infrastructure.signing

import com.openbank.audit.application.port.out.AnchorPq
import com.openbank.audit.infrastructure.persistence.AuditAnchorRepository
import io.quarkus.runtime.LaunchMode
import io.quarkus.runtime.StartupEvent
import io.quarkus.vertx.VertxContextSupport
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.jboss.logging.Logger

/**
 * ADR-0403 D5 boot checks that need the stored DATA, not just configuration: whether the anchor
 * table already holds dual (ML-DSA-carrying) anchors.
 *
 * - Dual anchors exist but no ML-DSA key is trusted: every one of them would verify BROKEN, a false
 *   tamper alarm. Boot is REFUSED in production (dev/test only warn: their software key is
 *   regenerated per boot, so old local dual anchors are expected to be untrusted).
 * - Dual anchors exist and new anchors are classical-only: boot WARNS rather than refuses. Refusing
 *   would take the whole audit service down for a configuration rollback, while the verifier's
 *   data-derived cutover already reports every such later anchor BROKEN (`mlDsaMissing`), which
 *   is the alarm that matters and cannot be silenced by configuration.
 */
@ApplicationScoped
class AnchorPqBootGuard(private val anchors: AuditAnchorRepository, private val pq: AnchorPq) {

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        check()
    }

    /** Runs the data-derived checks; returns the warning it logged, if any. */
    fun check(): String? {
        // A StartupEvent observer runs on the main thread, never an event loop, so blocking here is
        // the documented use of subscribeAndAwait; it supplies the Vert.x context Panache needs.
        val dualAnchors = VertxContextSupport.subscribeAndAwait { anchors.countDual() }
        return evaluate(dualAnchors, pq, LaunchMode.current())?.also { log.warn(it) }
    }

    companion object {
        private val log = Logger.getLogger(AnchorPqBootGuard::class.java)

        /** Throws to refuse boot; returns a warning to log, or null when nothing is wrong. */
        internal fun evaluate(dualAnchors: Long, pq: AnchorPq, launchMode: LaunchMode): String? {
            if (dualAnchors == 0L) return null
            if (!pq.trust.trustsAnyKey) {
                val message = "$dualAnchors dual audit anchor(s) are stored but no ML-DSA key is trusted " +
                    "(openbank.audit.anchor.ml-dsa-trusted-key-ids); every one would verify BROKEN"
                check(launchMode != LaunchMode.NORMAL) { message }
                return message
            }
            if (pq.signer == null) {
                return "$dualAnchors dual audit anchor(s) are stored but format=classical: every new " +
                    "classical-only anchor will verify BROKEN (mlDsaMissing, ADR-0403 D5)"
            }
            return null
        }
    }
}
