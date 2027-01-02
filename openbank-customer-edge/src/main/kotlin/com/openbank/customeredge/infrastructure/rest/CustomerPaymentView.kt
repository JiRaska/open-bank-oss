// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.core.StreamWriteFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.libs.domain.money.CurrencyCode
import jakarta.ws.rs.core.Response
import java.math.BigDecimal

/**
 * What a customer is shown of a payment rail's answer (ADR-0371 decision 7).
 *
 * A reject reason passes only when it is listed in [SHOWN_REASONS], because the customer can act on
 * it. Every other one reads [NEUTRAL_REASON], so a reason added to a rail later is neutral until
 * someone lists it here. Free-text details and the rail's processing fields are left out. A refused
 * request is shown through [CustomerPaymentError]. Staff and audit read the rail itself and keep the original values.
 */
internal object CustomerPaymentView {
    /** The neutral reason the domestic rail already uses. */
    const val NEUTRAL_REASON = "DECLINED"

    /** Shown for an approved payment that was not carried out, whatever the rail answered. */
    const val NOT_CARRIED_OUT = "The payment was not carried out"

    val SHOWN_REASONS = setOf(
        "INSUFFICIENT_FUNDS",
        "INVALID_ACCOUNT_NUMBER",
        "INVALID_BANK_CODE",
        "BENEFICIARY_ACCOUNT_CLOSED",
        "INVALID_IBAN",
        "INVALID_BIC",
        "AMOUNT_LIMIT_EXCEEDED",
        "TECHNICAL_ERROR",
        NEUTRAL_REASON,
    )

    private val PROCESSING_FIELDS =
        setOf("submittedAt", "updatedAt", "aggregateRevision", "schemeDispatchedAt", "rawMt", "version")
    private val REASON_FIELD = Regex(".*reason(code)?", RegexOption.IGNORE_CASE)
    private val DETAIL_FIELD = Regex(".*details?", RegexOption.IGNORE_CASE)

    /**
     * [response] with the same status and headers. A body that is not a JSON object or array, and so
     * cannot be projected, is not passed on.
     */
    fun of(mapper: ObjectMapper, response: Response): Response {
        val body = (response.entity as? String)?.takeIf { it.isNotBlank() } ?: return response
        val read = runCatching {
            // Amounts are JSON numbers here: 120.00 must stay 120.00.
            EdgeJson.decimalReader(mapper).without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).readTree(body)
        }.getOrNull()?.takeIf { it.isContainerNode }
        val shown = if (response.statusInfo.family == Response.Status.Family.SUCCESSFUL) {
            read?.also { project(it) }
        } else {
            (read as? ObjectNode)?.let { CustomerPaymentError.of(it, response.status) }
        }
        val writer = mapper.writer().with(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
        return Response.fromResponse(response).entity(shown?.let(writer::writeValueAsString) ?: "{}").build()
    }

    /**
     * The status of one SWIFT payment. Only these fields leave the edge: swift-service answers with the
     * whole message. The amount is in major units of its currency.
     */
    fun swiftStatus(mapper: ObjectMapper, message: JsonNode): ObjectNode {
        val out = mapper.createObjectNode()
        listOf("id", "status", "currency", "createdAt").forEach { out.set<JsonNode>(it, message.path(it)) }
        val currency = message.path("currency").asText()
        val digits = runCatching { CurrencyCode.of(currency) }.getOrNull()
            ?.takeIf { it.code == currency }?.defaultFractionDigits
        val minor = message.path("amountMinorUnits").takeIf { it.isIntegralNumber }?.longValue()
        if (digits != null && minor != null) out.put("amount", BigDecimal.valueOf(minor, digits).toPlainString())
        if (message.path("status").asText() == "REJECTED") out.put("rejectReason", NEUTRAL_REASON)
        return out
    }

    /** A company approval as its signers see it: the rail's own error text stays with the bank. */
    fun approval(approval: ObjectNode) {
        if (approval.path("releaseError").isTextual) approval.put("releaseError", NOT_CARRIED_OUT)
    }

    /** The outcome of releasing an approved payment, as the last signer sees it. */
    fun release(release: Map<String, Any?>): Map<String, Any?> =
        release.mapValues { (key, value) -> if (key == "error" && value != null) NOT_CARRIED_OUT else value }

    private fun project(node: JsonNode) {
        if (node is ObjectNode) {
            val fields = node.fieldNames().asSequence().toList()
            node.remove(fields.filter { it in PROCESSING_FIELDS || DETAIL_FIELD.matches(it) })
            fields.filter { REASON_FIELD.matches(it) && node.hasNonNull(it) }.forEach { field ->
                node.put(field, node.path(field).textValue()?.takeIf { it in SHOWN_REASONS } ?: NEUTRAL_REASON)
            }
        }
        node.forEach { project(it) }
    }
}
