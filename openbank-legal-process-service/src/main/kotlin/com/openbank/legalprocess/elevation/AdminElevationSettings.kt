// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration

/**
 * ADR-0406 D5. OFF unless a deployment turns it on; the sandbox gitops manifest does, and the
 * `admin-elevation-prod-disabled` gate refuses it anywhere else. As a second line, the service
 * refuses to START with elevation on while it is configured for production ISDS (`@Startup`, so
 * the refusal happens at boot, not on the first request).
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
) {
    init {
        check(!enabled || (isdsEnvironment != "PRODUCTION" && !isdsProduction)) {
            "openbank.authz.admin-elevation.enabled=true is refused in a production legal-process deployment (ADR-0406 D5)"
        }
        check(!ttl.isNegative && !ttl.isZero && ttl <= MAX_TTL) {
            "openbank.authz.admin-elevation.ttl must be in (0, $MAX_TTL]"
        }
        check(!restrictedTtl.isNegative && !restrictedTtl.isZero && restrictedTtl <= MAX_RESTRICTED_TTL) {
            "openbank.authz.admin-elevation.restricted-ttl must be in (0, $MAX_RESTRICTED_TTL]"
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
    }
}
