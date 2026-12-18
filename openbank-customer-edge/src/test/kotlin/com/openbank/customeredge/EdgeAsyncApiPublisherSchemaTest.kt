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
        require(schemaRef.startsWith("#/components/schemas/")) {
            "message payload must \$ref a component schema: '$schemaRef'"
        }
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

    /** Mirrors CustomerEdgeResource: the company is present only when acting for one. */
    private fun emitDeclineReview(publisher: EdgeAuditPublisher, eventType: String) {
        val personal = mapOf("upstreamStatus" to "202")
        listOf(personal, personal + ("actingForPartyId" to UUID.randomUUID().toString())).forEach {
            publisher.emit(
                eventType,
                partyId,
                "creditApplications.declineReview",
                "SUCCESS",
                resourceId = UUID.randomUUID().toString(),
                details = it,
            )
        }
    }

    /** Every body the REAL publisher serialises for [message]; unknown messages have no case. */
    private fun produce(message: Message): List<String>? {
        val sink = mutableListOf<String>()
        val emitter = capturingEmitter(sink)
        when (message.channel) {
            AUDIT -> {
                // The audit eventType is built dynamically, so this case accepts any message name; the reverse
                // direction (a documented message nothing emits) is covered by event-contract-code-agreement,
                // which requires every contract message name to appear as a literal in src/main.
                val publisher = EdgeAuditPublisher(mapper, emitter, clock)
                if (message.name == "LOAN_DECLINE_REVIEW_REQUESTED") {
                    emitDeclineReview(publisher, message.name)
                    return sink
                }
                publisher.emit(message.name, partyId, "op.example", "SUCCESS")
                publisher.emit(
                    message.name,
                    partyId,
                    "op.example",
                    "SUCCESS",
                    resourceId = UUID.randomUUID().toString(),
                    details = AUDIT_CASES[message.name] ?: DEFAULT_AUDIT_DETAILS,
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
                    mapOf(
                        "kycMethod" to "X",
                        "reason" to "r",
                        "platform" to "ios",
                        "appVersion" to "1.0",
                        "unset" to null,
                    ),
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

    private fun problemsFor(message: Message): List<String> {
        val label = "${message.channel}/${message.name}"
        val bodies = produce(message) ?: return listOf("$label: no producer case in this test")
        if (bodies.isEmpty()) return listOf("$label: publisher emitted nothing")
        return bodies.flatMap { body ->
            // Analytics dedup (and audit-service's entry id) depend on a producer-minted eventId. It is
            // deliberately NOT `required` in the schemas (older producers stay valid), so assert it here.
            val eventId = mapper.readTree(body).path("eventId").asText()
            val problems = mutableListOf<String>()
            if (runCatching { UUID.fromString(eventId) }.isFailure) problems += "$label: no UUID eventId"
            val schemaProblems = violations(message.schemaRef, body)
            if (schemaProblems.isNotEmpty()) {
                val hint = if (message.channel == AUDIT && message.name !in AUDIT_CASES) {
                    " (generic audit inputs did not satisfy a stricter schema: give " +
                        "'${message.name}' its own case in produce() with the operation, " +
                        "resourceId and details its call site really passes)"
                } else {
                    ""
                }
                problems += "$label -> ${message.schemaRef}: $schemaProblems$hint"
            }
            problems
        }
    }

    @Test
    fun `every AsyncAPI message validates against the schema it references when the real publisher emits it`() {
        val messages = messages()
        assertThat(messages).describedAs("messages read from the AsyncAPI file").hasSizeGreaterThan(MIN_MESSAGES)

        val failures = messages.flatMap { problemsFor(it) }
        if (failures.isNotEmpty()) fail<Unit>("AsyncAPI/publisher drift:\n" + failures.joinToString("\n"))
    }

    private fun firstBody(channel: String, name: String): ObjectNode {
        val message = messages().single { it.channel == channel && it.name == name }
        return mapper.readTree(requireNotNull(produce(message)).first()) as ObjectNode
    }

    private fun rejected(schema: String, mutate: (ObjectNode) -> Unit, base: ObjectNode): Boolean {
        val copy = base.deepCopy()
        mutate(copy)
        return violations("#/components/schemas/$schema", copy.toString()).isNotEmpty()
    }

    @Test
    fun `each analytics envelope rejects a mutated body, so its schema is not vacuous`() {
        data class Case(
            val schema: String,
            val channel: String,
            val name: String,
            val badKey: String,
            val dropped: String,
        )
        val cases = listOf(
            Case("CreditFunnelEnvelope", CREDIT, "credit.funnel.step", "step", "action"),
            Case("OnboardingFunnelEnvelope", ONBOARDING, "onboarding.funnel.step", "step", "sessionId"),
            Case("FeedbackEnvelope", FEEDBACK, "feedback.submitted", "category", "screenId"),
        )
        for (c in cases) {
            val base = firstBody(c.channel, c.name)
            val ref = "#/components/schemas/${c.schema}"
            assertThat(violations(ref, base.toString())).describedAs("${c.schema} baseline").isEmpty()
            assertThat(rejected(c.schema, { (it.get("payload") as ObjectNode).put(c.badKey, "BOGUS") }, base))
                .describedAs("${c.schema}: wrong payload.${c.badKey}").isTrue()
            assertThat(rejected(c.schema, { it.put("eventType", "wrong.type") }, base))
                .describedAs("${c.schema}: wrong eventType").isTrue()
            assertThat(rejected(c.schema, { (it.get("payload") as ObjectNode).remove(c.dropped) }, base))
                .describedAs("${c.schema}: missing payload.${c.dropped}").isTrue()
        }
        val feedback = firstBody("openbank.feedback.events", "feedback.submitted")
        assertThat(rejected("FeedbackEnvelope", { (it.get("payload") as ObjectNode).put("unexpected", "x") }, feedback))
            .describedAs("FeedbackEnvelope: extra payload key").isTrue()
    }

    @Test
    fun `AuditEvent rejects a malformed audit body`() {
        val base = firstBody(AUDIT, "CUSTOMER_PAYMENT_INITIATED")
        assertThat(violations("#/components/schemas/AuditEvent", base.toString())).isEmpty()
        assertThat(rejected("AuditEvent", { it.remove("operation") }, base)).describedAs("missing operation").isTrue()
        assertThat(rejected("AuditEvent", { it.put("actorType", "STAFF") }, base)).describedAs("actorType").isTrue()
        assertThat(rejected("AuditEvent", { it.putObject("nested").put("k", "v") }, base))
            .describedAs("nested payload object").isTrue()
    }

    private companion object {
        // Test working directory is the module directory under Gradle.
        const val ASYNCAPI_PATH = "../openbank-contracts/openbank-customer-edge/asyncapi.yaml"
        const val MIN_MESSAGES = 27
        const val AUDIT = "openbank.customer.audit"
        const val CREDIT = "openbank.credit.funnel.events"
        const val ONBOARDING = "openbank.onboarding.funnel.events"
        const val FEEDBACK = "openbank.feedback.events"

        // Details every generic audit emission carries; `eventId` is a collision probe (the producer drops it).
        val DEFAULT_AUDIT_DETAILS: Map<String, String?> = mapOf(
            "resourceType" to "PAYMENT",
            "traceId" to "t-1",
            "skipped" to null,
            "eventId" to "x",
        )

        // Message-specific audit details, keyed by message name, mirroring the call site. A message whose schema
        // also constrains `operation` or `resourceId` needs its own case in produce() instead.
        val AUDIT_CASES: Map<String, Map<String, String?>> = mapOf(
            "CUSTOMER_PAYMENT_INITIATED" to mapOf(
                "amount" to "100.00",
                "currency" to "EUR",
                "creditor" to "synthetic-creditor",
                "scaChallengeId" to "synthetic-challenge",
                "onBehalfOf" to null,
                "delegationId" to null,
            ),
        )
    }
}
