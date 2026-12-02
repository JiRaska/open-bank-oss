// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.kafka

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.notification.domain.model.NotificationLanguage
import java.math.BigDecimal
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import java.util.UUID

/**
 * Shared, strict input handling for the customer-MCP-channel notification consumers.
 *
 * Everything an event contributes to customer-visible text goes through here first, and a value
 * that does not match its closed shape is OMITTED rather than rendered: the notice still goes out
 * with generic wording, so a malformed or hostile field can neither suppress a security notice nor
 * smuggle text into one.
 */
internal object McpNotificationSupport {
    /** An allow-listed OAuth client id as the bank admits them: short, printable, no markup. */
    private val CLIENT_LABEL = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")
    private const val MAX_AMOUNT_DIGITS = 15

    fun clientLabel(raw: String?): String? = raw?.takeIf { CLIENT_LABEL.matches(it) }

    /** Validated by the shared domain type, not a hand-rolled pattern (identifier-validator ratchet). */
    fun currency(raw: String?): String? = raw?.takeIf { CurrencyCode.isCanonical(it) }

    /** `1 234,50` (cs) / `1,234.50` (en); `null` unless a positive, plain decimal of sane size. */
    fun amount(raw: String?, language: NotificationLanguage): String? {
        val value = raw?.let { runCatching { BigDecimal(it) }.getOrNull() } ?: return null
        if (value.signum() <= 0 || value.precision() > MAX_AMOUNT_DIGITS) return null
        val locale = if (language == NotificationLanguage.CS) Locale.forLanguageTag("cs-CZ") else Locale.ENGLISH
        return DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(locale)).format(value)
    }

    /** `en*` renders English; anything else, including absent, renders Czech (the app's default). */
    fun language(locale: String?): NotificationLanguage =
        if (locale?.lowercase()?.startsWith("en") == true) NotificationLanguage.EN else NotificationLanguage.CS

    fun JsonNode.canonicalId(field: String): UUID? {
        val value = path(field).takeIf { it.isTextual }?.textValue() ?: return null
        return runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString() == value }
    }

    fun JsonNode.text(field: String): String? = path(field).takeIf { it.isTextual }?.textValue()
}
