// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.vulnintel.infrastructure.config

import io.smallrye.config.WithDefault
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * A new agent does not act by default. Falsified by hand: flipping either default back to `true`
 * makes this red. Both are checked because either one alone decides the effective value when the
 * other source is absent.
 */
class KillSwitchDefaultTest {
    @Test
    fun `the kill switch is off unless an environment turns it on`() {
        val yaml = requireNotNull(javaClass.classLoader.getResource("application.yaml")).readText()
        val prodBlock = yaml.substringAfter("\nopenbank:\n")
        assertThat(prodBlock).contains("enabled: \${OPENBANK_VULN_INTEL_WATCHER_ENABLED:false}")
        val default = VulnIntelConfig::class.java.getMethod("enabled").getAnnotation(WithDefault::class.java)
        assertThat(default.value).isEqualTo("false")
    }
}
