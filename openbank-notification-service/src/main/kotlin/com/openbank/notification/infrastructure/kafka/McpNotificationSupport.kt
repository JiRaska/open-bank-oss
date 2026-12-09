// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.kafka

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.notification.domain.model.NotificationLanguage
import org.apache.kafka.clients.consumer.ConsumerRecord
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import java.util.UUID

/** Strict, shared input handling for the customer MCP notification consumers. */
internal object McpNotificationSupport {
    private val CLIENT_LABEL = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")
    private const val MAX_AMOUNT_DIGITS = 15

    fun clientLabel(raw: String?): String? = raw?.takeIf { CLIENT_LABEL.matches(it) }

    fun currency(raw: String?): String? = raw?.takeIf { CurrencyCode.isCanonical(it) }

    /** Localised fixed-point amount; malformed, non-positive and oversized values are omitted. */
    fun amount(raw: String?, language: NotificationLanguage): String? {
        val value = raw?.let { runCatching { BigDecimal(it) }.getOrNull() } ?: return null
        if (value.signum() <= 0 || value.precision() > MAX_AMOUNT_DIGITS) return null
        val locale = if (language == NotificationLanguage.CS) Locale.forLanguageTag("cs-CZ") else Locale.ENGLISH
        return DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(locale)).format(value)
    }

    fun language(locale: String?): NotificationLanguage =
        if (locale?.lowercase()?.startsWith("en") == true) NotificationLanguage.EN else NotificationLanguage.CS

    fun JsonNode.canonicalId(field: String): UUID? {
        val value = path(field).takeIf { it.isTextual }?.stringValueOpt()?.orElse(null) ?: return null
        return runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString() == value }
    }

    fun JsonNode.text(field: String): String? = path(field).takeIf { it.isTextual }?.stringValueOpt()?.orElse(null)

    /**
     * ADR-0252 taint exists only on the outbox row and its Kafka header, never in the event body.
     * The shared parser fails to REAL for absent/malformed values, so a stray body field or a
     * permissive value such as `1` cannot suppress a real customer notice.
     */
    fun isSynthetic(record: ConsumerRecord<*, *>): Boolean = SyntheticTaint.isTainted(
        record.headers().associate { header -> header.key() to header.value()?.toString(Charsets.UTF_8) },
    )
}
