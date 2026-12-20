// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.config

import com.openbank.transaction.application.port.`in`.PocketSide
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.TransactionType
import io.smallrye.config.EnvConfigSource
import io.smallrye.config.SmallRyeConfigBuilder
import io.smallrye.config.inject.ConfigProducerUtil
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * The bindings as SmallRye injects them: from the environment variable the manifest sets, through the
 * producer and converter CDI uses, into the type the constructor really declares.
 */
class ConfiguredRecordOnlyPolicyInjectionTest {

    private val seller = UUID.fromString("b0000000-0000-0000-0000-000000000001")
    private val debtor = UUID.fromString("b0000000-0000-0000-0000-000000000002")

    private fun policy(environment: String?): ConfiguredRecordOnlyPolicy {
        val constructor = ConfiguredRecordOnlyPolicy::class.java.constructors.single { it.parameterCount == 2 }
        val parameter = constructor.parameters[1]
        val config = SmallRyeConfigBuilder().addDefaultInterceptors()
            .withSources(EnvConfigSource(environment?.let { mapOf(VARIABLE to it) }.orEmpty(), ENV_ORDINAL))
            .build()
        val injected: Optional<List<String>> = ConfigProducerUtil.getValue(
            parameter.getAnnotation(ConfigProperty::class.java).name,
            parameter.parameterizedType,
            null,
            config,
        )
        return ConfiguredRecordOnlyPolicy(false, injected)
    }

    private fun ConfiguredRecordOnlyPolicy.credit(account: UUID) =
        mayRecord(RecordOnlyProducer.FACTORING, account, TransactionType.CREDIT, PocketSide.CREDIT)

    private fun ConfiguredRecordOnlyPolicy.debit(account: UUID) =
        mayRecord(RecordOnlyProducer.FACTORING, account, TransactionType.DEBIT, PocketSide.DEBIT)

    private fun assertFactoringClosedOthersOpen(policy: ConfiguredRecordOnlyPolicy, value: String?) {
        assertThat(policy.isConfigured(RecordOnlyProducer.FACTORING)).describedAs("[%s]", value).isFalse()
        assertThat(policy.credit(seller)).describedAs("factoring with [%s]", value).isFalse()
        assertThat(policy.debit(debtor)).describedAs("factoring with [%s]", value).isFalse()
        listOf(
            RecordOnlyProducer.INTEREST to TransactionType.INTEREST,
            RecordOnlyProducer.BILLING to TransactionType.FEE,
        ).forEach { (producer, type) ->
            assertThat(policy.isConfigured(producer)).describedAs("%s with [%s]", producer, value).isTrue()
            assertThat(policy.mayRecord(producer, seller, type, PocketSide.DEBIT))
                .describedAs("%s with [%s]", producer, value).isTrue()
        }
    }

    @Test
    fun `a valid value, spaces included, admits exactly its pairs`() {
        val policy = policy("CREDIT:$seller, DEBIT:$debtor")
        assertThat(policy.isConfigured(RecordOnlyProducer.FACTORING)).isTrue()
        assertThat(policy.credit(seller)).isTrue()
        assertThat(policy.debit(debtor)).isTrue()
        assertThat(policy.credit(debtor)).isFalse()
        assertThat(policy.debit(seller)).isFalse()
    }

    @Test
    fun `a missing, empty or blank value closes factoring only, without an error`() {
        listOf(null, "", "   ", " , ").forEach { value ->
            val errors = errorsDuring { assertFactoringClosedOthersOpen(policy(value), value) }
            assertThat(errors).describedAs("[%s]", value).isEmpty()
        }
    }

    @Test
    fun `a malformed value closes factoring only, and the error names the property and the bad entry`() {
        val value = "CREDIT:$seller,DEBIT:oops"
        val error = errorsDuring { assertFactoringClosedOthersOpen(policy(value), value) }.single()
        assertThat(error).contains("openbank.transaction.record-only.factoring-bindings", "DEBIT:oops")
            .doesNotContain(seller.toString())
    }

    private fun errorsDuring(block: () -> Unit): List<String> {
        val messages = mutableListOf<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                if (record.level.intValue() >= Level.SEVERE.intValue()) {
                    messages += record.parameters?.let { String.format(record.message, *it) } ?: record.message
                }
            }

            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger(ConfiguredRecordOnlyPolicy::class.java.name)
        logger.addHandler(handler)
        try {
            block()
        } finally {
            logger.removeHandler(handler)
        }
        return messages
    }

    private companion object {
        const val VARIABLE = "OPENBANK_TRANSACTION_RECORD_ONLY_FACTORING_BINDINGS"
        const val ENV_ORDINAL = 300
    }
}
