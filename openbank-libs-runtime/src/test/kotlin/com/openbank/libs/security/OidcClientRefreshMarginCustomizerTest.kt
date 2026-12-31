// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.security

import io.smallrye.config.PropertiesConfigSource
import io.smallrye.config.SmallRyeConfig
import io.smallrye.config.SmallRyeConfigBuilder
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

/** Uses service discovery on purpose: a missing `META-INF/services` entry must fail here. */
class OidcClientRefreshMarginCustomizerTest {
    @Test
    fun `the default client and any named client get the margin`() {
        val config = config()

        listOf("", "m2m.", "mcp-balance-reader.", "\"quoted.name\".").forEach { client ->
            assertThat(config.margin(client)).describedAs("client '%s'", client).isEqualTo(Duration.ofSeconds(30))
        }
    }

    @Test
    fun `a service can override one client without changing the others`() {
        val config = config("quarkus.oidc-client.m2m.refresh-token-time-skew" to "5S")

        assertThat(config.margin("m2m.")).isEqualTo(Duration.ofSeconds(5))
        assertThat(config.margin("ledger.")).isEqualTo(Duration.ofSeconds(30))
        assertThat(config.margin("")).isEqualTo(Duration.ofSeconds(30))
    }

    @Test
    fun `the margin is not listed as a property, so Quarkus cannot report it as unrecognized`() {
        assertThat(config().propertyNames).noneMatch { it.contains(PROPERTY) }
    }

    @Test
    fun `the user session setting of quarkus-oidc is untouched`() {
        assertThat(config().getOptionalValue("quarkus.oidc.token.$PROPERTY", String::class.java)).isEmpty
    }

    private fun SmallRyeConfig.margin(client: String): Duration =
        Duration.parse("PT" + getValue("quarkus.oidc-client.$client$PROPERTY", String::class.java))

    private fun config(vararg properties: Pair<String, String>): SmallRyeConfig = SmallRyeConfigBuilder()
        .addDiscoveredCustomizers()
        .withSources(PropertiesConfigSource(mapOf(*properties), "test", SERVICE_CONFIG_ORDINAL))
        .build()

    private companion object {
        const val PROPERTY = "refresh-token-time-skew"
        const val SERVICE_CONFIG_ORDINAL = 250
    }
}
