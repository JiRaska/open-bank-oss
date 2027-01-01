// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.kyb.infrastructure.registry

import com.openbank.kyb.domain.model.IdentifierScheme
import com.openbank.kyb.domain.model.LegalEntityIdentifier
import com.openbank.kyb.domain.model.RegistryExtract
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class SandboxFactoringEvidenceTest {
    private val ico = LegalEntityIdentifier.of(IdentifierScheme.CZ_ICO, "00000001")

    private fun accepts(
        demoEnabled: Boolean = true,
        switch: Boolean = true,
        source: String = RegistryExtract.SANDBOX_DEMO_SOURCE,
    ): Boolean {
        val demo = mockk<DemoEntity> { every { isDemo(ico) } returns demoEnabled }
        val extract = mockk<RegistryExtract> {
            every { identifier } returns ico
            every { this@mockk.source } returns source
        }
        return SandboxFactoringEvidence(demo, switch).accepts(extract)
    }

    @Test
    fun `the demo company is accepted only with both switches on`() {
        assertThat(accepts()).isTrue()
        assertThat(accepts(demoEnabled = false)).isFalse()
        assertThat(accepts(switch = false)).isFalse()
        assertThat(accepts(source = "ares")).isFalse()
    }
}
