// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.core.StreamWriteFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import jakarta.ws.rs.core.Response

/**
 * What a customer is shown of a payment rail's answer (ADR-0374 D13).
 *
 * A reject reason passes only when it is listed in [SHOWN_REASONS], because the customer can act on
 * it. Every other one reads [NEUTRAL_REASON], so a reason added to a rail later is neutral until
 * someone lists it here. Free-text details and the rail's processing fields are left out. A refused
 * request (4xx) keeps its validation details. An error text that names an unlisted reason or a control
 * is replaced as a whole. Staff and audit read the rail itself and keep the original values.
 */
internal object CustomerPaymentView {
    /** The neutral reason the domestic rail already uses. */
    const val NEUTRAL_REASON = "DECLINED"

    /** Shown for an approved payment that was not carried out, whatever the rail answered. */
    const val NOT_CARRIED_OUT = "The payment was not carried out"

    /** Shown instead of an error text that names an unlisted reason or a control. */
    const val NOT_ACCEPTED = "The request was not accepted"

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

    /** The error contract's own detail fields; a payment's `rejectDetail` is not one of them. */
    private val VALIDATION_DETAIL_FIELDS = setOf("detail", "details")

    /** An error code, or the customer's own input: neither is a text the rail wrote. */
    private const val CODE_FIELD = "code"
    private const val INPUT_FIELD = "rejectedValue"

    private val CONSTANT = Regex("[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+")
    private val CONTROL = Regex(
        "sanction|screening|fraud|frozen|blocked|restrict|suspicio|compliance|(?<![a-z])(?:aml|hold|held)(?![a-z])",
        RegexOption.IGNORE_CASE,
    )

    /**
     * [response] with the same status and headers. A body that is not a JSON object or array, and so
     * cannot be projected, is not passed on.
     */
    fun of(mapper: ObjectMapper, response: Response): Response {
        val body = (response.entity as? String)?.takeIf { it.isNotBlank() } ?: return response
        val node = runCatching {
            // Amounts are JSON numbers here: 120.00 must stay 120.00.
            EdgeJson.decimalReader(mapper).without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).readTree(body)
        }.getOrNull()?.takeIf { it.isContainerNode }
        val refused = response.statusInfo.family == Response.Status.Family.CLIENT_ERROR
        node?.let { project(it, refused) }
        if (response.statusInfo.family != Response.Status.Family.SUCCESSFUL) node?.let(::neutraliseTexts)
        val writer = mapper.writer().with(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
        val shown = node?.let(writer::writeValueAsString)
        return Response.fromResponse(response).entity(shown ?: "{}").build()
    }

    /** A company approval as its signers see it: the rail's own error text stays with the bank. */
    fun approval(approval: ObjectNode) {
        if (approval.path("releaseError").isTextual) approval.put("releaseError", NOT_CARRIED_OUT)
    }

    /** The outcome of releasing an approved payment, as the last signer sees it. */
    fun release(release: Map<String, Any?>): Map<String, Any?> =
        release.mapValues { (key, value) -> if (key == "error" && value != null) NOT_CARRIED_OUT else value }

    private fun project(node: JsonNode, refused: Boolean) {
        if (node is ObjectNode) {
            val names = node.fieldNames().asSequence().toList()
            node.remove(names.filter { it in PROCESSING_FIELDS || isWithheldDetail(it, refused) })
            names.filter { REASON_FIELD.matches(it) && node.hasNonNull(it) }.forEach { name ->
                val reason = node.path(name)
                if (!reason.isTextual || reason.textValue() !in SHOWN_REASONS) node.put(name, NEUTRAL_REASON)
            }
        }
        node.forEach { project(it, refused) }
    }

    private fun isWithheldDetail(name: String, refused: Boolean): Boolean =
        DETAIL_FIELD.matches(name) && !(refused && name in VALIDATION_DETAIL_FIELDS)

    private fun neutraliseTexts(node: JsonNode) {
        if (node is ObjectNode) neutraliseFields(node)
        if (node is ArrayNode) neutraliseItems(node)
        node.forEach(::neutraliseTexts)
    }

    private fun neutraliseFields(node: ObjectNode) {
        // Some rails repeat the code in a text field.
        val code = node.path(CODE_FIELD).textValue()
        node.fieldNames().asSequence().filter { it != INPUT_FIELD }.toList().forEach { name ->
            val text = node.path(name).textValue() ?: return@forEach
            if (text == code) {
                if (CONTROL.containsMatchIn(text)) node.put(name, NEUTRAL_REASON)
            } else if (namesUnlistedReason(text)) {
                node.put(name, NOT_ACCEPTED)
            }
        }
    }

    private fun neutraliseItems(node: ArrayNode) {
        for (index in 0 until node.size()) {
            val text = node.path(index).textValue() ?: continue
            if (namesUnlistedReason(text)) node.set(index, TextNode(NOT_ACCEPTED))
        }
    }

    private fun namesUnlistedReason(text: String): Boolean =
        CONTROL.containsMatchIn(text) || CONSTANT.findAll(text).any { it.value !in SHOWN_REASONS }
}
