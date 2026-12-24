// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import io.smallrye.config.EnvConfigSource
import io.smallrye.config.SmallRyeConfigBuilder
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.Optional

class AppVersionPolicyTest {

    private fun policy(minimum: String? = null, latest: String? = null, storeUrl: String? = null) = AppVersionPolicy(
        iosMinimum = Optional.ofNullable(minimum),
        iosLatest = Optional.ofNullable(latest),
        iosStoreUrl = Optional.ofNullable(storeUrl),
        androidMinimum = Optional.empty(),
        androidLatest = Optional.empty(),
        androidStoreUrl = Optional.empty(),
    )

    @Test
    fun `nothing configured means no requirement on either platform`() {
        assertThat(policy().toWire()).isEqualTo(mapOf("ios" to emptyMap<String, String>(), "android" to emptyMap()))
    }

    @Test
    fun `a configured platform publishes its values and leaves the other one alone`() {
        assertThat(policy("1.4.0", "1.10.2", "https://apps.example/openbank").toWire()).isEqualTo(
            mapOf(
                "ios" to mapOf(
                    "minimumVersion" to "1.4.0",
                    "latestVersion" to "1.10.2",
                    "storeUrl" to "https://apps.example/openbank",
                ),
                "android" to emptyMap(),
            ),
        )
    }

    @Test
    fun `versions compare as numbers in every part`() {
        // As text each of these pairs would sort the other way round.
        listOf("1.9.0" to "1.10.0", "9.0.0" to "10.0.0", "1.0.9" to "1.0.10").forEach { (older, newer) ->
            assertThat(checkNotNull(AppVersion.parse(older)) < checkNotNull(AppVersion.parse(newer)))
                .describedAs("$older < $newer").isTrue()
            assertThat(older > newer).describedAs("$older > $newer as text").isTrue()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["1.4", "1.4.0.1", "v1.4.0", "1.4.0-beta", "1.04.0", "1.-4.0", " 1.4.0", "1.4.9999999999"])
    fun `a malformed version is refused and the message names the key`(value: String) {
        assertThatThrownBy { policy(minimum = value) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("openbank.edge.app-version-policy.ios.minimum-version")
        assertThatThrownBy { policy(latest = value) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("openbank.edge.app-version-policy.ios.latest-version")
    }

    @Test
    fun `a minimum above the latest version is refused, an equal one is not`() {
        // As text "1.10.0" is below "1.9.0", so a text comparison would let this through.
        assertThatThrownBy { policy(minimum = "1.10.0", latest = "1.9.0") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(policy(minimum = "1.10.0", latest = "1.10.0").toWire()["ios"]).containsKey("minimumVersion")
    }

    @Test
    fun `a minimum without the latest version is refused, the latest version alone is not`() {
        assertThatThrownBy { policy(minimum = "1.4.0") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("latest-version")
        assertThat(policy(latest = "1.4.0").toWire()["ios"]).isEqualTo(mapOf("latestVersion" to "1.4.0"))
    }

    @Test
    fun `an empty environment value counts as not set`() {
        val source = EnvConfigSource(mapOf("OPENBANK_EDGE_APP_VERSION_POLICY_IOS_MINIMUM_VERSION" to ""), ENV_ORDINAL)
        val config = SmallRyeConfigBuilder().withSources(source).build()

        assertThat(config.getOptionalValue("${AppVersionPolicy.PREFIX}.ios.minimum-version", String::class.java))
            .isEmpty()
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["http://apps.example/x", "apps.example/x", "javascript:alert(1)", "https://", "https://u:p@a.io"],
    )
    fun `a store address that is not plain https is refused`(value: String) {
        assertThatThrownBy { policy(storeUrl = value) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("openbank.edge.app-version-policy.ios.store-url")
    }

    @Test
    fun `the documented environment names reach the configuration keys`() {
        val keys = listOf("ios", "android").flatMap { platform ->
            listOf("minimum-version", "latest-version", "store-url").map { "$platform.$it" }
        }
        val environment = keys.associate {
            "OPENBANK_EDGE_APP_VERSION_POLICY_" + it.uppercase().replace('.', '_').replace('-', '_') to "value of $it"
        }
        val config = SmallRyeConfigBuilder().withSources(EnvConfigSource(environment, ENV_ORDINAL)).build()

        keys.forEach {
            assertThat(config.getOptionalValue("${AppVersionPolicy.PREFIX}.$it", String::class.java))
                .contains("value of $it")
        }
    }

    private companion object {
        const val ENV_ORDINAL = 300
    }
}
