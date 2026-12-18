// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import com.openbank.customeredge.infrastructure.audit.EdgeAuditPublisher
import com.openbank.customeredge.infrastructure.credit.CreditFunnelPublisher
import com.openbank.customeredge.infrastructure.feedback.FeedbackPublisher
import com.openbank.customeredge.infrastructure.feedback.FeedbackSubmission
import com.openbank.customeredge.infrastructure.onboarding.OnboardingFunnelPublisher
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.smallrye.reactive.messaging.kafka.Record
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.fail
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.junit.jupiter.api.Test
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * ADR-0006 / #18779. `oasdiff`-style gates compare a contract with its own previous version and the
 * name-level code-agreement gate checks property NAMES, so a schema that never matched its producer
 * stayed wrong while everything was green: all 27 audit messages referenced the nested
 * `AnalyticsEnvelope` while `EdgeAuditPublisher` emits a flat body.
 *
 * This test closes that. The message list is READ FROM the AsyncAPI file; each message is produced
 * by the real publisher, the serialised body is captured at the emitter, and it must validate
 * against the schema the message itself references. A message with no producer case below fails
 * the test (it is never skipped), so adding a message forces a producer case to be written.
 */
class EdgeAsyncApiPublisherSchemaTest {

    private val mapper = ObjectMapper()
    private val clock: Clock = Clock.fixed(Instant.parse("2026-07-07T10:00:00Z"), ZoneOffset.UTC)
    private val spec: JsonNode = ObjectMapper(YAMLFactory()).readTree(File(ASYNCAPI_PATH))
    private val partyId = UUID.randomUUID().toString()

    private data class Message(val channel: String, val name: String, val schemaRef: String)

    private fun messages(): List<Message> {
        val out = mutableListOf<Message>()
        for ((_, channel) in spec.path("channels").properties()) {
            val address = channel.path("address").asText()
            for ((_, ref) in channel.path("messages").properties()) {
                val msg = resolve(ref.path("\$ref").asText())
                val schemaRef = msg.path("payload").path("\$ref").asText()
                out += Message(address, msg.path("name").asText(), schemaRef)
            }
        }
        return out
    }

    private fun resolve(ref: String): JsonNode {
        require(ref.startsWith("#/components/messages/")) { "unsupported message ref '$ref'" }
        return spec.path("components").path("messages").path(ref.substringAfterLast('/'))
    }

    /** Validates [body] against the component schema [schemaRef] with format assertions ON. */
    private fun violations(schemaRef: String, body: String): Set<String> {
        require(schemaRef.startsWith("#/components/schemas/")) { "message payload must \$ref a component schema: '$schemaRef'" }
        val root = mapper.createObjectNode()
        root.put("\$ref", schemaRef)
        root.set<ObjectNode>("components", spec.path("components").deepCopy())
        val config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build()
        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(root, config)
        return schema.validate(mapper.readTree(body)).map { it.message }.toSet()
    }

    private fun capturingEmitter(sink: MutableList<String>): Emitter<Record<String, String>> =
        mockk<Emitter<Record<String, String>>> {
            every { send(any<Record<String, String>>()) } answers {
                sink += firstArg<Record<String, String>>().value()
                CompletableFuture.completedFuture(null)
            }
        }

    /** Every body the REAL publisher serialises for [message]; unknown messages have no case. */
    private fun produce(message: Message): List<String>? {
        val sink = mutableListOf<String>()
        val emitter = capturingEmitter(sink)
        when (message.channel) {
            "openbank.customer.audit" -> {
                val publisher = EdgeAuditPublisher(mapper, emitter, clock)
                publisher.emit(message.name, partyId, "op.example", "SUCCESS")
                publisher.emit(
                    message.name,
                    partyId,
                    "op.example",
                    "SUCCESS",
                    resourceId = UUID.randomUUID().toString(),
                    details = mapOf("resourceType" to "PAYMENT", "traceId" to "t-1", "skipped" to null, "eventId" to "x"),
                )
            }
            "openbank.credit.funnel.events" -> {
                if (message.name != "credit.funnel.step") return null
                CreditFunnelPublisher(mapper, emitter, clock, SimpleMeterRegistry())
                    .emit(UUID.fromString(partyId), "QUOTE", "QUOTE_REQUESTED")
            }
            "openbank.onboarding.funnel.events" -> {
                if (message.name != "onboarding.funnel.step") return null
                val publisher = OnboardingFunnelPublisher(mapper, emitter, clock, SimpleMeterRegistry())
                val session = UUID.randomUUID().toString()
                publisher.emit(session, "WELCOME", "STEP_VIEWED")
                publisher.emit(
                    session,
                    "SIGN",
                    "SIGN_FAIL",
                    mapOf("kycMethod" to "X", "reason" to "r", "platform" to "ios", "appVersion" to "1.0", "unset" to null),
                )
            }
            "openbank.feedback.events" -> {
                if (message.name != "feedback.submitted") return null
                val publisher = FeedbackPublisher(mapper, emitter, clock, SimpleMeterRegistry())
                publisher.emit(feedback(full = true))
                publisher.emit(feedback(full = false))
            }
            else -> return null
        }
        return sink
    }

    private fun feedback(full: Boolean) = FeedbackSubmission(
        reference = "FB-1",
        partyId = partyId,
        screenId = "home",
        category = "BUG",
        comment = "c",
        platform = "ios".takeIf { full },
        appVersion = "1.0".takeIf { full },
        osVersion = "18".takeIf { full },
        locale = "cs".takeIf { full },
        theme = "dark".takeIf { full },
        sessionId = "s".takeIf { full },
        screenshotKey = "k".takeIf { full },
        screenshotBytes = if (full) 10 else 0,
        screenshotStatus = if (full) "STORED" else "NONE",
    )

    @Test
    fun `every AsyncAPI message validates against the schema it references when the real publisher emits it`() {
        val messages = messages()
        assertThat(messages).describedAs("messages read from the AsyncAPI file").hasSizeGreaterThan(MIN_MESSAGES)

        val failures = mutableListOf<String>()
        val exercised = mutableSetOf<String>()
        for (message in messages) {
            val bodies = produce(message)
            if (bodies == null) {
                failures += "${message.channel}/${message.name}: no producer case in this test"
                continue
            }
            if (bodies.isEmpty()) {
                failures += "${message.channel}/${message.name}: publisher emitted nothing"
                continue
            }
            exercised += message.name
            bodies.forEach { body ->
                val problems = violations(message.schemaRef, body)
                if (problems.isNotEmpty()) failures += "${message.channel}/${message.name} -> ${message.schemaRef}: $problems"
            }
        }
        if (failures.isNotEmpty()) fail<Unit>("AsyncAPI/publisher drift:\n" + failures.joinToString("\n"))
        assertThat(exercised).hasSize(messages.map { it.name }.toSet().size)
    }

    @Test
    fun `the validator rejects a body that does not match, so a pass above is not vacuous`() {
        val sink = mutableListOf<String>()
        EdgeAuditPublisher(mapper, capturingEmitter(sink), clock).emit("CUSTOMER_X", partyId, "op", "SUCCESS")
        val body = mapper.readTree(sink.single()) as ObjectNode
        assertThat(violations("#/components/schemas/AuditEvent", body.toString())).isEmpty()

        body.remove("eventId")
        assertThat(violations("#/components/schemas/AuditEvent", body.toString())).isNotEmpty()
        // The nested analytics envelope must not accept a flat audit body.
        assertThat(violations("#/components/schemas/AnalyticsEnvelope", sink.single())).isNotEmpty()
    }

    private companion object {
        // Test working directory is the module directory under Gradle.
        const val ASYNCAPI_PATH = "../openbank-contracts/openbank-customer-edge/asyncapi.yaml"
        const val MIN_MESSAGES = 27
    }
}
