// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.security

import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.domain.error.Unavailable
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.config.EnvConfigSource
import io.smallrye.config.SmallRyeConfigBuilder
import io.smallrye.config.inject.ConfigProducerUtil
import jakarta.ws.rs.ForbiddenException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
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
class FactoringJournalBindingsTest {

    private val seller = UUID.fromString("b0000000-0000-0000-0000-000000000001")
    private val debtor = UUID.fromString("b0000000-0000-0000-0000-000000000002")
    private val funding = listOf("DEBIT" to null, "CREDIT" to seller, "CREDIT" to null, "CREDIT" to null)
    private val collection = listOf("DEBIT" to debtor, "CREDIT" to null)

    private fun bindings(environment: String?): FactoringJournalBindings {
        val constructor = FactoringJournalBindings::class.java.constructors.single { it.parameterCount == 1 }
        val parameter = constructor.parameters.single()
        val config = SmallRyeConfigBuilder().addDefaultInterceptors()
            .withSources(EnvConfigSource(environment?.let { mapOf(VARIABLE to it) }.orEmpty(), ENV_ORDINAL))
            .build()
        val injected: Optional<List<String>> = ConfigProducerUtil.getValue(
            parameter.getAnnotation(ConfigProperty::class.java).name,
            parameter.parameterizedType,
            null,
            config,
        )
        return FactoringJournalBindings(injected)
    }

    private fun machine(client: String): SecurityIdentity {
        val token = mockk<JsonWebToken>()
        every { token.subject } returns "subject-of-$client"
        every { token.getClaim<Any?>("azp") } returns client
        every { token.getClaim<Any?>("preferred_username") } returns "service-account-$client"
        return mockk { every { principal } returns token }
    }

    private fun refused(
        bindings: FactoringJournalBindings,
        lines: List<Pair<String, UUID?>>,
        synthetic: Boolean = true,
        because: String = "",
    ) {
        assertThatThrownBy { bindings.requireAllowed(machine(FACTORING), synthetic) { lines } }
            .isInstanceOf(ForbiddenException::class.java).hasMessageContaining(because)
    }

    /** 503 with Retry-After through the fleet mapper, and the property name stays in our log. */
    private fun unavailable(bindings: FactoringJournalBindings, lines: List<Pair<String, UUID?>>) {
        listOf(true, false).forEach { synthetic ->
            val thrown = catchThrowable { bindings.requireAllowed(machine(FACTORING), synthetic) { lines } }
            assertThat(thrown).isInstanceOf(Unavailable::class.java)
            val response = DomainExceptionMapper().toResponse(thrown as Unavailable)
            assertThat(response.status).isEqualTo(SERVICE_UNAVAILABLE)
            assertThat(response.getHeaderString("Retry-After")).isEqualTo("30")
            assertThat(thrown.clientMessage).doesNotContain("bindings")
        }
    }

    private fun accepted(bindings: FactoringJournalBindings, lines: List<Pair<String, UUID?>>) {
        assertThatCode { bindings.requireAllowed(machine(FACTORING), true) { lines } }.doesNotThrowAnyException()
    }

    private fun assertUnavailableForFactoringOnly(bindings: FactoringJournalBindings) {
        listOf(funding, collection, listOf("DEBIT" to null, "CREDIT" to null)).forEach {
            unavailable(bindings, it)
        }
        assertOthersAreNotRead(bindings)
    }

    private fun assertOthersAreNotRead(bindings: FactoringJournalBindings) {
        val others = listOf("openbank-interest", "openbank-transaction", "openbank-lending").map(::machine) +
            mockk<SecurityIdentity> { every { principal } returns mockk(relaxed = true) }
        others.forEach { identity ->
            listOf(true, false).forEach { synthetic ->
                assertThatCode {
                    bindings.requireAllowed(identity, synthetic) { error("the lines of another caller were read") }
                }.doesNotThrowAnyException()
            }
        }
    }

    @Test
    fun `a valid value, spaces included, admits the two journals factoring posts`() {
        val bindings = bindings("CREDIT:$seller, DEBIT:$debtor")
        accepted(bindings, funding)
        accepted(bindings, collection)
        assertOthersAreNotRead(bindings)
    }

    @Test
    fun `a journal without any customer account is accepted`() {
        accepted(bindings(VALID), listOf("DEBIT" to null, "CREDIT" to null))
    }

    @Test
    fun `an account outside the pairs is refused, also next to an allowed one`() {
        val other = UUID.fromString("b0000000-0000-0000-0000-000000000003")
        refused(bindings(VALID), listOf("DEBIT" to null, "CREDIT" to other), because = "outside")
        refused(bindings(VALID), listOf("DEBIT" to debtor, "CREDIT" to other), because = "outside")
        refused(bindings(VALID), listOf("DEBIT" to other, "CREDIT" to seller), because = "outside")
    }

    @Test
    fun `the configured account on the other side is refused`() {
        refused(bindings(VALID), listOf("DEBIT" to seller, "CREDIT" to null), because = "outside")
        refused(bindings(VALID), listOf("DEBIT" to null, "CREDIT" to debtor), because = "outside")
    }

    @Test
    fun `a journal that is not synthetic is refused`() {
        refused(bindings(VALID), funding, synthetic = false, because = "synthetic")
    }

    @Test
    fun `a missing, empty or blank value is 503 for factoring only, without an error`() {
        listOf(null, "", "   ", " , ").forEach { value ->
            assertThat(errorsDuring { assertUnavailableForFactoringOnly(bindings(value)) })
                .describedAs("[%s]", value).isEmpty()
        }
    }

    @Test
    fun `a malformed value is 503 for factoring only, and the error names the property and the bad entry`() {
        listOf("DEBIT:oops", "BOTH:$debtor", "$debtor").forEach { bad ->
            val error = errorsDuring { assertUnavailableForFactoringOnly(bindings("CREDIT:$seller,$bad")) }.single()
            assertThat(error).contains("openbank.ledger.factoring-bindings", bad).doesNotContain(seller.toString())
        }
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
        val logger = Logger.getLogger(FactoringJournalBindings::class.java.name)
        logger.addHandler(handler)
        try {
            block()
        } finally {
            logger.removeHandler(handler)
        }
        return messages
    }

    private companion object {
        const val FACTORING = "openbank-factoring"
        const val VARIABLE = "OPENBANK_LEDGER_FACTORING_BINDINGS"
        const val ENV_ORDINAL = 300
        const val SERVICE_UNAVAILABLE = 503
        const val VALID =
            "CREDIT:b0000000-0000-0000-0000-000000000001,DEBIT:b0000000-0000-0000-0000-000000000002"
    }
}
