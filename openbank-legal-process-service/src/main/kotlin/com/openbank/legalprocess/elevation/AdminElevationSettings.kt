// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration
import java.util.Optional

/**
 * ADR-0406 D5, the authoritative control. Elevation is OFF unless a deployment turns it on, and the
 * service then refuses to START unless the deployment label is exactly `sandbox`: no trimming, no
 * case folding, and a missing label is refused. `@Startup` makes this a boot failure rather than a
 * failure on the first request. Elevation against production ISDS is refused as well. The
 * `admin-elevation-prod-disabled` gate is defence in depth. Neither stops someone who deliberately
 * labels a production deployment `sandbox`.
 */
@Startup
@ApplicationScoped
internal class AdminElevationSettings(
    @ConfigProperty(name = "openbank.authz.admin-elevation.enabled", defaultValue = "false")
    val enabled: Boolean,
    @ConfigProperty(name = "openbank.authz.admin-elevation.require-approval", defaultValue = "true")
    val requireApproval: Boolean,
    @ConfigProperty(name = "openbank.authz.admin-elevation.ttl", defaultValue = "PT60M")
    val ttl: Duration,
    /** ADR-0406 D7: the restricted (tipping-off) scope's own, shorter TTL. */
    @ConfigProperty(name = "openbank.authz.admin-elevation.restricted-ttl", defaultValue = "PT30M")
    val restrictedTtl: Duration,
    @ConfigProperty(name = "legal.isds.environment", defaultValue = "PUBLIC_TEST")
    isdsEnvironment: String,
    @ConfigProperty(name = "legal.isds.production.enabled", defaultValue = "false")
    isdsProduction: Boolean,
    @ConfigProperty(name = "openbank.deployment-environment")
    deploymentEnvironment: Optional<String>,
    @ConfigProperty(name = "authz.enforce", defaultValue = "true")
    authzEnforced: Boolean,
) {
    init {
        check(!enabled || authzEnforced) {
            "admin elevation requires authz.enforce=true (ADR-0406)"
        }
        check(!enabled || deploymentEnvironment.orElse("") == SANDBOX) {
            "admin elevation is refused: the deployment environment is not exactly '$SANDBOX' (ADR-0406 D5)"
        }
        check(!enabled || (isdsEnvironment != "PRODUCTION" && !isdsProduction)) {
            "admin elevation is refused in a production-ISDS legal-process deployment (ADR-0406 D5)"
        }
        check(!ttl.isNegative && !ttl.isZero && ttl <= MAX_TTL) {
            "openbank.authz.admin-elevation.ttl must be in (0, $MAX_TTL]"
        }
        check(!restrictedTtl.isNegative && !restrictedTtl.isZero && restrictedTtl <= MAX_RESTRICTED_TTL) {
            "the restricted elevation TTL must be in (0, $MAX_RESTRICTED_TTL]"
        }
    }

    /**
     * Restricted access needs a second person in EVERY environment, sandbox included: per-scope and
     * independent of [requireApproval], which only governs the ordinary scope.
     */
    fun approvalRequired(restricted: Boolean): Boolean = restricted || requireApproval

    fun ttlFor(restricted: Boolean): Duration = if (restricted) minOf(restrictedTtl, ttl) else ttl

    companion object {
        val MAX_TTL: Duration = Duration.ofMinutes(60)
        val MAX_RESTRICTED_TTL: Duration = Duration.ofMinutes(30)
        const val SANDBOX = "sandbox"
    }
}
