// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.account.infrastructure.elevation

import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty

/**
 * ADR-0406 D5 / slice 2. OFF unless a deployment turns it on; only the sandbox gitops manifest
 * does, and the `admin-elevation-prod-disabled` gate refuses it anywhere else (this service is
 * listed in `rules.yaml: admin_elevation.services`, so the gate also requires this declaration).
 */
@ApplicationScoped
class AdminElevationSettings(
    @ConfigProperty(name = "openbank.authz.admin-elevation.enabled", defaultValue = "false")
    val enabled: Boolean,
)
