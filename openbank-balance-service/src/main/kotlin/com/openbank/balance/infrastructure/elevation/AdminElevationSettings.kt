// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.balance.infrastructure.elevation

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional

/**
 * ADR-0406 D5, the authoritative control in this service. Elevation is OFF unless a deployment turns
 * it on, and the service then refuses to START unless the deployment label is exactly `sandbox`: no
 * trimming, no case folding, and a missing label is refused. `@Startup` makes this a boot failure
 * rather than a failure on the first request. The `admin-elevation-prod-disabled` gate is defence in
 * depth. Neither stops someone who deliberately labels a production deployment `sandbox`.
 */
@Startup
@ApplicationScoped
class AdminElevationSettings(
    @ConfigProperty(name = "openbank.authz.admin-elevation.enabled", defaultValue = "false")
    val enabled: Boolean,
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
    }

    private companion object {
        const val SANDBOX = "sandbox"
    }
}
