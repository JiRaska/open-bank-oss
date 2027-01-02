// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * What a customer is shown when a payment rail does not carry out a request (ADR-0371 decision 7).
 *
 * Built field by field from what is listed here, so whatever a rail adds stays out. A code passes only
 * when it is in [CODES]. A rail's own sentence passes only on a 400, which is about what the caller
 * typed, and only when it does not touch on a control; field errors pass the same test.
 */
internal object CustomerPaymentError {
    const val NOT_ACCEPTED = "The request was not accepted"

    /** After a server error the payment may exist, so this must not say that it does not. */
    const val NO_ANSWER = "The request could not be confirmed"

    val CODES = setOf(
        "ACCOUNT_NOT_FOUND",
        "AMOUNT_SCALE_EXCEEDED",
        "BAD_REQUEST",
        "CONFLICT",
        "CURRENCY_NOT_ALLOWED",
        "CURRENCY_UNSUPPORTED",
        "DUPLICATE_REQUEST",
        "FORBIDDEN",
        "IDEMPOTENCY_KEY_REUSED",
        "IDEMPOTENCY_REQUEST_IN_PROGRESS",
        "INTERNAL_ERROR",
        "INVALID_AMOUNT",
        "INVALID_CURRENCY",
        "NOT_FOUND",
        "UNAUTHORIZED",
        "VALIDATION_ERROR",
    ) + CustomerPaymentView.SHOWN_REASONS

    /** The edge's own neutral answers, see [DelegatedBoundCreate]. Their texts are ours. */
    private val EDGE_CODES = setOf("PAYMENT_NOT_ACCEPTED", "PAYMENT_TEMPORARILY_UNAVAILABLE", "PAYMENT_STATUS_UNKNOWN")

    private val TRACE_FIELDS = listOf("correlationId", "traceId", "timestamp")
    private val TEXT_FIELDS = listOf("error", "message", "detail")
    private val FIELD_ERROR_LISTS = listOf("details", "violations")

    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_SERVER_ERROR = 500

    private val WORD_BREAK = Regex("(?<=[a-z0-9])(?=[A-Z])|[^\\p{L}\\p{N}]+")
    private val CONSTANT = Regex("[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+")
    private val CONTROL = Regex(
        "sanction|screen|fraud|froze|freez|block|restrict|suspic|suspect|complian|launder|terror|embargo|" +
            "watchlist|enforce|seiz|insolven|investigat|\\b(?:aml|cft|pep|kyc|hold|held|risk|court|police)\\b",
    )

    fun of(answer: ObjectNode, status: Int): ObjectNode {
        val code = answer.path("code").textValue()
        if (code in EDGE_CODES) return answer
        val out = answer.objectNode()
        if (answer.path("status").isInt) out.set<JsonNode>("status", answer.path("status"))
        if (answer.path("retryable").isBoolean) out.set<JsonNode>("retryable", answer.path("retryable"))
        TRACE_FIELDS.filter { answer.path(it).isTextual }.forEach { out.set<JsonNode>(it, answer.path(it)) }
        if (code != null) out.put("code", shownCode(code))
        TEXT_FIELDS.forEach { field ->
            val text = answer.path(field).textValue() ?: return@forEach
            out.put(field, if (text == code || !text.contains(' ')) shownCode(text) else shownText(text, status))
        }
        FIELD_ERROR_LISTS.forEach { field -> fieldErrors(answer.path(field), out, field) }
        return out
    }

    private fun shownCode(code: String): String = code.takeIf { it in CODES } ?: CustomerPaymentView.NEUTRAL_REASON

    private fun shownText(text: String, status: Int): String = when {
        status >= HTTP_SERVER_ERROR -> NO_ANSWER
        status == HTTP_BAD_REQUEST && isAboutInput(text) -> text
        else -> NOT_ACCEPTED
    }

    /** Only entries that name a field: anything else in the list is the rail's own text. */
    private fun fieldErrors(list: JsonNode, out: ObjectNode, name: String) {
        val named = list.filter { it.path("field").isTextual }.takeIf { it.isNotEmpty() } ?: return
        val shown = out.putArray(name)
        named.forEach { entry ->
            val message = entry.path("message").textValue().orEmpty()
            val field = entry.path("field").textValue()
            val item = shown.addObject()
            item.put("field", if (isAboutInput(field)) field else "request")
            item.put("message", if (isAboutInput(message)) message else NOT_ACCEPTED)
            // The caller's own input.
            if (entry.has("rejectedValue")) item.set<JsonNode>("rejectedValue", entry.path("rejectedValue"))
        }
    }

    /** `amlHold`, `AML_HOLD` and `aml hold` are the same words here. */
    private fun isAboutInput(text: String): Boolean =
        !CONTROL.containsMatchIn(text.split(WORD_BREAK).joinToString(" ").lowercase()) &&
            CONSTANT.findAll(text).all { it.value in CODES }
}
