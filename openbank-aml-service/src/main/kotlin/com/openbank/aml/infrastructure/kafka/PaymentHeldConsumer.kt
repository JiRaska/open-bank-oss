// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.aml.infrastructure.kafka

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.aml.application.port.`in`.AmlCaseUseCase
import com.openbank.aml.application.port.`in`.CreateAmlCaseCommand
import com.openbank.aml.domain.model.AmlCase
import com.openbank.aml.domain.model.AmlRiskLevel
import com.openbank.aml.domain.model.CaseOrigin
import com.openbank.aml.domain.model.PaymentInitiator
import com.openbank.aml.domain.model.ScreeningType
import com.openbank.libs.messaging.EventRetry
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.jboss.logging.Logger
import java.util.UUID

/**
 * Opens the ONE case of each review of a held payment (ADR-0374 D3, D13).
 *
 * A payment rail writes `PAYMENT_HELD` to its outbox in the transaction that moves the payment to
 * HELD, so a hold whose case request was lost cannot exist; this consumer turns the request into a
 * case, idempotent on the case key. The rail calls no case endpoint for a hold.
 *
 * The event is rail-neutral, so this is one consumer for every rail: the channel lists the rails'
 * event topics and every other event type on them is ignored.
 *
 * The case key is DERIVED here from the rail and the payment id, and an event that claims any other
 * key is refused. The key is what a rail later accepts a decision from, and it is the namespace that
 * separates a rail's case from a confidential pack-monitoring one, so a producer does not get to
 * choose it. Holding the key is not enough either: the case is opened with the origin
 * [CaseOrigin.PAYMENT_HOLD_INTAKE], which only this class states, and a row of any other origin found
 * under the key is not taken for the hold's case: `AmlCaseService.createCase` refuses, the event is
 * dead-lettered, and the payment stays held until it expires into rejection.
 *
 * Opening the case depends on NOTHING but this service's own database. A rail that could not read
 * the debtor's standing sends no party, and the usual reason is that the account authority is
 * unreachable; asking that same authority here would park the hold in the dead-letter queue exactly
 * when it most needs a reviewer. The case is opened with what the event carries, its party left
 * unset, and the party-resolution sweep fills it in from the account afterwards.
 *
 * Failure rule, as for the other consumers of this service: an event that is not a held-payment
 * event is ignored; a held-payment event that cannot be read, or whose case cannot be written, is
 * rethrown so the dead-letter queue parks it. Acking it would leave a payment HELD with nobody
 * asked to decide it, until it expires.
 */
@ApplicationScoped
class PaymentHeldConsumer(
    private val cases: AmlCaseUseCase,
    private val objectMapper: ObjectMapper,
    private val meters: MeterRegistry,
) {
    private val log = Logger.getLogger(PaymentHeldConsumer::class.java)

    @Incoming(CHANNEL)
    suspend fun consume(record: ConsumerRecord<String, String>) {
        val held = record.value()?.let { read(it, record.topic()) }
        if (held == null) {
            meters.counter(METRIC, "outcome", "ignored").increment()
            return
        }
        val case = EventRetry.withRetry(
            log,
            "held payment case intake",
            held.paymentId,
            isRetryable = EventRetry.RETRY_UNLESS_DETERMINISTIC,
        ) {
            cases.createCase(
                CreateAmlCaseCommand(
                    idempotencyKey = held.caseKey,
                    origin = CaseOrigin.PAYMENT_HOLD_INTAKE,
                    // Null when the rail could not name it; never looked up here (see the class comment).
                    partyId = held.debtorPartyId,
                    accountId = held.debtorAccountId,
                    transactionId = held.paymentId,
                    customerReference = held.customerReference,
                    screeningType = ScreeningType.TRANSACTION_MONITORING,
                    // HIGH opens the case UNDER_REVIEW: a held payment is waiting on it.
                    riskLevel = AmlRiskLevel.HIGH,
                    alertCode = ALERT_CODE,
                    alertDetail = held.detail,
                    matchedEntity = held.matchedEntity,
                    paymentInitiator = held.initiator,
                ),
            )
        }
        meters.counter(METRIC, "outcome", "case_opened").increment()
        log.infof(
            "Held %s payment %s: case %s (%s, party %s)",
            held.rail,
            held.paymentId,
            case.id,
            case.status,
            if (case.partyEstablished) "known" else "unresolved",
        )
    }

    private fun read(payload: String, topic: String): HeldPayment? = try {
        parse(objectMapper.readTree(payload))?.also {
            // A rail speaks for its own payments only, and the broker says whose topic this is.
            require(RAIL_OF_TOPIC[topic] == it.rail) { "rail ${it.rail} does not publish on this topic" }
        }
    } catch (e: IllegalArgumentException) {
        meters.counter(METRIC, "outcome", "rejected").increment()
        throw e
    } catch (e: com.fasterxml.jackson.core.JsonProcessingException) {
        meters.counter(METRIC, "outcome", "rejected").increment()
        throw IllegalArgumentException("payment event is not JSON", e)
    }

    /** A `PAYMENT_HELD` event, reduced to what a case needs. */
    data class HeldPayment(
        val paymentId: UUID,
        val rail: String,
        val caseKey: String,
        val debtorAccountId: UUID,
        val debtorPartyId: UUID?,
        val customerReference: String,
        val detail: String,
        val matchedEntity: String?,
        val initiator: PaymentInitiator?,
    )

    companion object {
        const val CHANNEL = "payment-held-in"
        const val EVENT_TYPE = "PAYMENT_HELD"

        /** Alert code of a hold's case; a rail releases only on a decision of a case that carries it. */
        const val ALERT_CODE = "PAYMENT_HELD"

        /** The rail that owns each topic of the channel. An event about any other rail is refused. */
        val RAIL_OF_TOPIC = mapOf(
            "openbank.domestic.payment.events" to "DOMESTIC",
            "openbank.payments.swift.event" to "SWIFT",
            "openbank.sepa.payment.events" to "SEPA",
        )
        const val METRIC = "openbank.aml.payment_held.events"

        /** A rail keeps what its reviewer must see below this; anything longer is cut, and says so. */
        const val MAX_DETAIL = 16_000
        private const val CUT = " [cut: the event lists more]"
        private const val MAX_INITIATOR = 255
        private const val MAX_REFERENCE = 128
        private const val MAX_MATCHED_ENTITY = 255
        private val RAIL = Regex("[A-Z][A-Z0-9_]{0,31}")

        /**
         * The key of the case that [review] of the hold on [paymentId] of [rail] opens.
         *
         * A decision covers the reasons its case was opened for. A rail that finds a new reason at
         * release keeps the payment held and asks for another review, and each review is a case of
         * its own: the first under the key a hold has always had, review 2, 3, … with the number
         * appended. Every one of them is in the reserved hold namespace.
         */
        fun caseKey(rail: String, paymentId: UUID, review: Int = 1): String =
            "${AmlCase.PAYMENT_HOLD_KEY_PREFIX}${rail.lowercase()}:$paymentId" + if (review > 1) ":$review" else ""

        /** Absent means the first review; anything but a whole number from 1 up is not a review. */
        private fun review(node: JsonNode): Int {
            val value = node.path("review")
            if (value.isMissingNode || value.isNull) return 1
            require(value.isIntegralNumber && value.canConvertToInt() && value.intValue() >= 1) {
                "review is not a review number"
            }
            return value.intValue()
        }

        /** `null` for any other event type on a rail's topic. */
        fun parse(node: JsonNode?): HeldPayment? {
            require(node != null && node.isObject) { "payment event is not a JSON object" }
            if (node.path("eventType").asText() != EVENT_TYPE) return null
            val paymentId = node.uuid("paymentId")
            val rail = node.path("rail").asText("")
            require(rail.matches(RAIL)) { "rail is not a rail code" }
            val key = caseKey(rail, paymentId, review(node))
            require(node.path("caseKey").asText() == key) { "caseKey is not this review's case key" }
            val party = node.path("debtorPartyId")
            val reference = node.path("customerReference").asText("").trim()
            require(reference.isNotEmpty() && reference.length <= MAX_REFERENCE) { "customerReference is missing" }
            return HeldPayment(
                paymentId = paymentId,
                rail = rail,
                caseKey = key,
                debtorAccountId = node.uuid("debtorAccountId"),
                debtorPartyId = if (party.isMissingNode || party.isNull) null else node.uuid("debtorPartyId"),
                customerReference = reference,
                detail = detail(rail, node).let {
                    if (it.length <= MAX_DETAIL) it else it.take(MAX_DETAIL - CUT.length) + CUT
                },
                matchedEntity = matchedEntity(node),
                initiator = initiator(node),
            )
        }

        /** Absent when the rail does not say who created the payment. A value that cannot be stored is refused. */
        private fun initiator(node: JsonNode): PaymentInitiator? {
            fun text(field: String): String? = node.path(field).textValue()?.trim()?.ifEmpty { null }
                ?.also { require(it.length <= MAX_INITIATOR) { "$field is too long" } }
            val account = text("initiatedBy")
            val person = text("initiatorPersonId")
            return if (account == null && person == null) null else PaymentInitiator(account, person)
        }

        private fun JsonNode.uuid(field: String): UUID {
            val value = path(field)
            require(value.isTextual) { "$field is missing" }
            return runCatching { UUID.fromString(value.textValue()) }
                .getOrElse { throw IllegalArgumentException("$field is not a UUID", it) }
        }

        /** What the reviewer reads first: why it is held, then each control that did not simply allow. */
        private fun detail(rail: String, node: JsonNode): String {
            val reasons = node.path("reasons").mapNotNull { it.asText().ifBlank { null } }
            val steps = node.path("steps").filter { it.path("outcome").asText() in setOf("DECIDED", "UNAVAILABLE") }
                .joinToString("; ") { step ->
                    val evidence = step.path("evidence").properties().asSequence()
                        .joinToString(", ") { (key, value) -> "$key=${value.asText()}" }
                    listOf(
                        step.path("step").asText(),
                        step.path("decision").asText(step.path("outcome").asText()),
                        step.path("reason").asText(""),
                        evidence,
                    ).filter { it.isNotBlank() }.joinToString(" ")
                }
            return "$rail payment held: ${reasons.joinToString(", ").ifBlank { "no reason given" }}. " +
                "Expires ${node.path("expiresAt").asText("only by a decision")}. $steps"
        }

        private fun matchedEntity(node: JsonNode): String? = node.path("steps")
            .flatMap { it.path("evidence").properties().asSequence().toList() }
            .firstOrNull { (key, _) -> key.endsWith("_matched_entity") }
            ?.value?.asText()?.ifBlank { null }?.take(MAX_MATCHED_ENTITY)
    }
}
