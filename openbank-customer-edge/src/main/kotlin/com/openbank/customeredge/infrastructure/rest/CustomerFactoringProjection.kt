// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import jakarta.ws.rs.core.Response
import java.time.LocalDate

internal object CustomerFactoringProjection {
    fun list(page: JsonNode?, offset: Int, response: Response.ResponseBuilder): Response {
        val rows = page?.path("items")
        val more = page?.path("hasMore")
        if (rows == null || !rows.isArray || more?.isBoolean != true) {
            return invalidResponse()
        }
        if (rows.size() > PAGE_SIZE) return invalidResponse()
        // Project a fixed set of fields; upstream additions and error bodies stay internal.
        val items = rows.map { row ->
            val item = FIELDS.associateWith { key ->
                row.path(key).takeIf { it.isTextual }?.textValue()
                    ?: return invalidResponse()
            }
            if (!valid(item)) return invalidResponse()
            item
        }
        val hasMore = more.booleanValue() && offset <= MAX_OFFSET - PAGE_SIZE
        return response.entity(mapOf("items" to items, "hasMore" to hasMore)).build()
    }

    // A price only. The bank issues a separate binding offer after underwriting and verification.
    fun price(node: JsonNode?, response: Response.ResponseBuilder): Response {
        if (node == null || !node.isObject) return invalidResponse()
        val available = node.path("available")
        if (!available.isBoolean || node.path("currency").textValue() != "CZK") return invalidResponse()
        val projection = mutableMapOf<String, Any>("available" to available.booleanValue(), "currency" to "CZK")
        if (!available.booleanValue()) {
            if (PRICE_FIELDS.any { node.hasNonNull(it) }) return invalidResponse()
        } else {
            for (name in PRICE_FIELDS) {
                val value = node.path(name).takeIf { it.isTextual }?.textValue() ?: return invalidResponse()
                if (value.length > MAX_PRICE_LENGTH || !MONEY.matches(value)) return invalidResponse()
                projection[name] = value
            }
            if (node.path("advance").textValue().toBigDecimal().signum() == 0) return invalidResponse()
        }
        return response.entity(projection).build()
    }

    private fun invalidResponse(): Response = Response.status(Response.Status.BAD_GATEWAY).build()

    private fun valid(item: Map<String, String>): Boolean = item.getValue("currency") == "CZK" &&
        item.getValue("status") in PUBLIC_STATUSES &&
        MONEY.matches(item.getValue("originalValue")) &&
        MONEY.matches(item.getValue("fundedAmount")) &&
        item.values.none { it.isBlank() } &&
        runCatching { LocalDate.parse(item.getValue("dueDate")).toString() == item["dueDate"] }.getOrDefault(false)

    private const val PAGE_SIZE = 20
    const val MAX_OFFSET = 100_000
    private const val MAX_PRICE_LENGTH = 20
    private val PRICE_FIELDS = listOf("advance", "fee", "reserveRelease")
    private val MONEY = Regex("[0-9]+[.][0-9]{2}")
    private val PUBLIC_STATUSES = setOf(
        "SUBMITTED",
        "VERIFIED",
        "APPROVED",
        "FUNDING_PENDING",
        "FUNDED",
        "RECOURSE_PENDING",
        "RECOURSED",
        "SETTLED",
    )
    private val FIELDS = listOf("id", "invoiceNumber", "dueDate", "originalValue", "fundedAmount", "status", "currency")
}
