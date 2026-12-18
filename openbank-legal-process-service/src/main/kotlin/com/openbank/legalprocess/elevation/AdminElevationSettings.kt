// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration
import java.util.Optional

/**
 * ADR-0406 D5. OFF unless a deployment turns it on; the sandbox gitops manifest does, and the
 * `admin-elevation-prod-disabled` gate refuses it anywhere else. As a second line, the service
 * refuses to START with elevation on unless the deployment declares itself a sandbox
 * (`openbank.deployment.environment` = `sandbox`, set only by the sandbox manifest) and is not
 * configured for production ISDS (`@Startup`, so the refusal happens at boot, not on the first
 * request). The environment check is keyed on the deployment, not on ISDS: a production copy of
 * the manifest that kept ISDS on its test endpoint would otherwise boot elevated. An absent
 * environment is refused, so a deployment that never says what it is fails closed.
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
    @ConfigProperty(name = "legal.isds.environment", defaultValue = "PUBLIC_TEST")
    isdsEnvironment: String,
    @ConfigProperty(name = "legal.isds.production.enabled", defaultValue = "false")
    isdsProduction: Boolean,
    @ConfigProperty(name = "openbank.deployment.environment")
    deploymentEnvironment: Optional<String>,
) {
    init {
        val environment = deploymentEnvironment.orElse("").trim()
        check(!enabled || environment.equals(SANDBOX, ignoreCase = true)) {
            "admin elevation is refused: deployment environment is '$environment', only '$SANDBOX' may enable it (ADR-0406 D5)"
        }
        check(!enabled || (isdsEnvironment != "PRODUCTION" && !isdsProduction)) {
            "admin elevation is refused in a production-ISDS legal-process deployment (ADR-0406 D5)"
        }
        check(!ttl.isNegative && !ttl.isZero && ttl <= MAX_TTL) {
            "openbank.authz.admin-elevation.ttl must be in (0, $MAX_TTL]"
        }
    }

    companion object {
        val MAX_TTL: Duration = Duration.ofMinutes(60)
        const val SANDBOX = "sandbox"
    }
}
