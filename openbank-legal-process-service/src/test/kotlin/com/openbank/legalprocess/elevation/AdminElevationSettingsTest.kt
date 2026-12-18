// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Optional

/** ADR-0406 D5 runtime backstop: elevation boots only in a deployment that says it is the sandbox. */
class AdminElevationSettingsTest {
    private fun settings(
        enabled: Boolean,
        environment: String?,
        isdsEnvironment: String = "PUBLIC_TEST",
        isdsProduction: Boolean = false,
    ) = AdminElevationSettings(
        enabled = enabled,
        requireApproval = true,
        ttl = Duration.ofMinutes(60),
        isdsEnvironment = isdsEnvironment,
        isdsProduction = isdsProduction,
        deploymentEnvironment = Optional.ofNullable(environment),
    )

    @Test
    fun `enabled in the sandbox boots`() {
        assertDoesNotThrow { settings(enabled = true, environment = "sandbox") }
    }

    @Test
    fun `enabled with no deployment environment is refused`() {
        assertThrows(IllegalStateException::class.java) { settings(enabled = true, environment = null) }
        assertThrows(IllegalStateException::class.java) { settings(enabled = true, environment = " ") }
    }

    @Test
    fun `enabled in any non-sandbox environment is refused even against test ISDS`() {
        for (env in listOf("production", "prod", "staging", "sandbox-prod")) {
            assertThrows(IllegalStateException::class.java) { settings(enabled = true, environment = env) }
        }
    }

    @Test
    fun `enabled in the sandbox against production ISDS is still refused`() {
        assertThrows(IllegalStateException::class.java) {
            settings(enabled = true, environment = "sandbox", isdsProduction = true)
        }
        assertThrows(IllegalStateException::class.java) {
            settings(enabled = true, environment = "sandbox", isdsEnvironment = "PRODUCTION")
        }
    }

    @Test
    fun `disabled boots in every environment, including none`() {
        for (env in listOf(null, "production", "sandbox")) {
            assertDoesNotThrow { settings(enabled = false, environment = env) }
        }
    }
}
