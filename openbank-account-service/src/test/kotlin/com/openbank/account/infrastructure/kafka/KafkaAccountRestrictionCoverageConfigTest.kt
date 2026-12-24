// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.kafka

import io.smallrye.config.EnvConfigSource
import io.smallrye.config.PropertiesConfigSource
import io.smallrye.config.SmallRyeConfig
import io.smallrye.config.SmallRyeConfigBuilder
import io.smallrye.config.source.yaml.YamlConfigSource
import org.apache.kafka.clients.admin.AdminClientConfig
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The coverage Admin client must speak the protocol the connector is configured for.
 *
 * `application.yaml` spells the connector settings as dotted leaf keys. The YAML source registers those
 * with quotes (`…smallrye-kafka."security.protocol"`), and Kafka ignores a quoted key. The client then
 * runs PLAINTEXT against the TLS listener, reads TLS bytes as a frame length and dies with an
 * OutOfMemoryError; every standing read is UNKNOWN from then on.
 *
 * The configuration is built from the real `application.yaml`, never from a hand-written property map,
 * because an unquoted map cannot reproduce the defect.
 */
class KafkaAccountRestrictionCoverageConfigTest {
    @Test
    fun `mTLS settings declared as dotted YAML keys reach the Admin client`() {
        val properties = KafkaAccountRestrictionCoverage.adminConfig(config(MTLS_ENV))

        val effective = AdminClientConfig(properties)
        assertThat(effective.getString("security.protocol")).isEqualTo("SSL")
        assertThat(effective.getString("ssl.keystore.location")).isEqualTo("/keystore/user.p12")
        assertThat(effective.getString("ssl.keystore.type")).isEqualTo("PKCS12")
        assertThat(effective.getPassword("ssl.keystore.password").value()).isEqualTo("test-keystore")
        assertThat(effective.getString("ssl.truststore.location")).isEqualTo("/truststore/ca.p12")
        assertThat(effective.getString("ssl.truststore.type")).isEqualTo("PKCS12")
        assertThat(effective.getPassword("ssl.truststore.password").value()).isEqualTo("test-truststore")
        assertThat(effective.getList("bootstrap.servers")).containsExactly("broker.test:9093")
        assertThat(properties.keys).noneMatch { it.contains('"') }
    }

    @Test
    fun `without deployment settings the Admin client stays PLAINTEXT with no key material`() {
        val properties = KafkaAccountRestrictionCoverage.adminConfig(config(emptyMap()))

        assertThat(AdminClientConfig(properties).getString("security.protocol")).isEqualTo("PLAINTEXT")
        assertThat(properties.keys).noneMatch { "store.location" in it || "store.password" in it }
    }

    @Test
    fun `an unquoted override wins over the quoted YAML key`() {
        val override = mapOf("${KafkaAccountRestrictionCoverage.CONNECTOR_PREFIX}security.protocol" to "SSL")

        val properties = KafkaAccountRestrictionCoverage.adminConfig(config(emptyMap(), override))

        assertThat(properties["security.protocol"]).isEqualTo("SSL")
    }

    @Test
    fun `an environment override of the unquoted name wins over the quoted YAML key`() {
        val env = mapOf("MP_MESSAGING_CONNECTOR_SMALLRYE_KAFKA_SECURITY_PROTOCOL" to "SSL")

        val properties = KafkaAccountRestrictionCoverage.adminConfig(config(env))

        assertThat(properties["security.protocol"]).isEqualTo("SSL")
    }

    private fun config(env: Map<String, String>, override: Map<String, String> = emptyMap()): SmallRyeConfig =
        SmallRyeConfigBuilder()
            .addDefaultInterceptors()
            .withSources(YamlConfigSource("application.yaml", File("src/main/resources/application.yaml").readText()))
            .withSources(EnvConfigSource(env, ENV_ORDINAL))
            .withSources(PropertiesConfigSource(override, "override", OVERRIDE_ORDINAL))
            .build()

    private companion object {
        const val ENV_ORDINAL = 300
        const val OVERRIDE_ORDINAL = 500
        val MTLS_ENV = mapOf(
            "KAFKA_BOOTSTRAP_SERVERS" to "broker.test:9093",
            "KAFKA_SECURITY_PROTOCOL" to "SSL",
            "KAFKA_SSL_KEYSTORE_LOCATION" to "/keystore/user.p12",
            "KAFKA_SSL_KEYSTORE_TYPE" to "PKCS12",
            "KAFKA_SSL_KEYSTORE_PASSWORD" to "test-keystore",
            "KAFKA_SSL_TRUSTSTORE_LOCATION" to "/truststore/ca.p12",
            "KAFKA_SSL_TRUSTSTORE_TYPE" to "PKCS12",
            "KAFKA_SSL_TRUSTSTORE_PASSWORD" to "test-truststore",
        )
    }
}
