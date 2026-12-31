// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import io.quarkus.runtime.Startup
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import java.time.Duration
import java.util.Optional

/** ADR-0406 D5 runtime backstop: elevation boots only in a deployment that says it is the sandbox. */
class AdminElevationSettingsTest {
    private fun settings(
        enabled: Boolean,
        environment: String?,
        isdsEnvironment: String = "PUBLIC_TEST",
        isdsProduction: Boolean = false,
        authzEnforced: Boolean = true,
    ) = AdminElevationSettings(
        enabled = enabled,
        requireApproval = true,
        ttl = Duration.ofMinutes(60),
        restrictedTtl = Duration.ofMinutes(30),
        isdsEnvironment = isdsEnvironment,
        isdsProduction = isdsProduction,
        deploymentEnvironment = Optional.ofNullable(environment),
        authzEnforced = authzEnforced,
    )

    @Test
    fun `elevation requires enforced authorization`() {
        assertThrows(IllegalStateException::class.java) {
            settings(enabled = true, environment = "sandbox", authzEnforced = false)
        }
        assertDoesNotThrow { settings(enabled = false, environment = "sandbox", authzEnforced = false) }
    }

    @Test
    fun `enabled in the sandbox boots`() {
        assertDoesNotThrow { settings(enabled = true, environment = "sandbox") }
    }

    @Test
    fun `enabled anywhere but exactly sandbox is refused, even against test ISDS`() {
        val refused = listOf(
            null, "", " ", "Sandbox", "SANDBOX", " sandbox", "sandbox ", "sandbox\n", "s\u0430ndbox", "sandbox-prod",
            "production", "prod", "staging",
        )
        for (env in refused) {
            val start = Executable { settings(enabled = true, environment = env) }
            assertThrows(IllegalStateException::class.java, start, "env=[$env]")
        }
    }

    @Test
    fun `the check runs at boot, not on first use`() {
        assertTrue(AdminElevationSettings::class.java.isAnnotationPresent(Startup::class.java))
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
