// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.config

import io.smallrye.config.EnvConfigSource
import io.smallrye.config.PropertiesConfigSource
import io.smallrye.config.SmallRyeConfigBuilder
import io.smallrye.config.source.yaml.YamlConfigSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/** The retained old image must disable its removed consumer without discovering a phantom channel. */
class LegacyWorkerMessagingConfigTest {
    private val manifest: Path = Path.of(
        "..",
        "openbank-infra",
        "gitops",
        "components",
        "payments",
        "transaction-temporal-workers.yaml",
    )

    @Suppress("UNCHECKED_CAST")
    private fun documents(): List<Map<String, Any?>> = Files.newBufferedReader(manifest).use {
        Yaml().loadAll(it).toList().filterIsInstance<Map<String, Any?>>()
    }

    @Suppress("UNCHECKED_CAST")
    private fun legacyDeployment(documents: List<Map<String, Any?>>): Map<String, Any?> = documents.single {
        it["kind"] == "Deployment" &&
            (it["metadata"] as Map<String, Any?>)["name"].toString().startsWith("transaction-worker-legacy-")
    }

    @Suppress("UNCHECKED_CAST")
    private fun deployedEnv(deployment: Map<String, Any?>): Map<String, String> {
        val spec = (deployment["spec"] as Map<String, Any?>)["template"] as Map<String, Any?>
        val podSpec = (spec["spec"] as Map<String, Any?>)
        val containers = podSpec["containers"] as List<Map<String, Any?>>
        val container = containers.single { it["name"] == "transaction-service" }
        return (container["env"] as List<Map<String, Any?>>)
            .filter { it["value"] != null }
            .associate { it["name"].toString() to it["value"].toString() }
    }

    @Test
    fun `legacy worker resolves the exact disabled channel without a phantom payment channel`() {
        val documents = documents()
        val deployment = legacyDeployment(documents)
        val deploymentName = (deployment["metadata"] as Map<String, Any?>)["name"]
        val configMap = documents.single {
            it["kind"] == "ConfigMap" &&
                (it["metadata"] as Map<String, Any?>)["name"] ==
                "$deploymentName-msg-override"
        }
        val data = configMap["data"] as Map<String, Any?>
        val properties = Properties().apply { load(StringReader(data["override.properties"].toString())) }
        val config = SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withSources(
                YamlConfigSource(requireNotNull(javaClass.classLoader.getResource("application.yaml"))),
                EnvConfigSource(deployedEnv(deployment), 300),
                PropertiesConfigSource(properties, "legacy-worker-override", 500),
            )
            .build()

        assertThat(config.getValue("mp.messaging.incoming.payment-scheme-accepted.enabled", Boolean::class.java))
            .isFalse()
        assertThat(config.propertyNames.filter { it.startsWith("mp.messaging.incoming.payment.") }).isEmpty()
        assertThat(deployedEnv(deployment)).doesNotContainKey(
            "MP_MESSAGING_INCOMING_PAYMENT_SCHEME_ACCEPTED_ENABLED",
        )
    }

    @Test
    fun `environment override reproduces the phantom payment channel`() {
        val config = SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withSources(
                EnvConfigSource(
                    mapOf("MP_MESSAGING_INCOMING_PAYMENT_SCHEME_ACCEPTED_ENABLED" to "false"),
                    300,
                ),
            )
            .build()

        assertThat(config.propertyNames).contains("mp.messaging.incoming.payment.scheme.accepted.enabled")
    }
}
