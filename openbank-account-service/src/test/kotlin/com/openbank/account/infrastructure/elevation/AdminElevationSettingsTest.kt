// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.elevation

import io.quarkus.runtime.Startup
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Optional

/** ADR-0406 D5: this service boots with elevation on only in a deployment that says it is the sandbox. */
class AdminElevationSettingsTest {
    private fun settings(enabled: Boolean, environment: String?, authzEnforced: Boolean = true) =
        AdminElevationSettings(enabled, Optional.ofNullable(environment), authzEnforced)

    @Test
    fun `elevation requires enforced authorization`() {
        assertThrows(IllegalStateException::class.java) {
            settings(enabled = true, environment = "sandbox", authzEnforced = false)
        }
        assertDoesNotThrow { settings(enabled = false, environment = "sandbox", authzEnforced = false) }
    }

    @Test
    fun `enabled with no deployment environment is refused`() {
        assertThrows(IllegalStateException::class.java) { settings(enabled = true, environment = null) }
    }

    @Test
    fun `enabled anywhere but exactly sandbox is refused`() {
        val refused = listOf(
            "", " ", "Sandbox", "SANDBOX", " sandbox", "sandbox ", "sandbox\n", "s\u0430ndbox", "sandbox-prod",
            "production", "prod", "staging",
        )
        for (env in refused) {
            assertThrows(
                IllegalStateException::class.java,
                { settings(enabled = true, environment = env) },
                "env=[$env]",
            )
        }
    }

    @Test
    fun `enabled in the sandbox boots, and disabled boots everywhere`() {
        assertDoesNotThrow { settings(enabled = true, environment = "sandbox") }
        for (env in listOf(null, "production", "sandbox")) {
            assertDoesNotThrow { settings(enabled = false, environment = env) }
        }
    }

    @Test
    fun `the check runs at boot, not on first use`() {
        assertTrue(AdminElevationSettings::class.java.isAnnotationPresent(Startup::class.java))
    }
}
