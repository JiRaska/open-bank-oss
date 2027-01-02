// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.kyb.infrastructure.registry

import com.openbank.kyb.application.port.out.FactoringSandboxEvidence
import com.openbank.kyb.domain.model.RegistryExtract
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty

/**
 * Lets the fictitious sandbox company use synthetic factoring. It takes two switches: the demo company
 * itself and this one. Both are off by default, and only the sandbox deployment may set them.
 */
@ApplicationScoped
class SandboxFactoringEvidence(
    private val demo: DemoEntity,
    @ConfigProperty(name = "openbank.kyb.demo-entity.factoring-evidence", defaultValue = "false")
    private val enabled: Boolean,
) : FactoringSandboxEvidence {
    override fun accepts(extract: RegistryExtract): Boolean =
        enabled && extract.source == RegistryExtract.SANDBOX_DEMO_SOURCE && demo.isDemo(extract.identifier)
}
