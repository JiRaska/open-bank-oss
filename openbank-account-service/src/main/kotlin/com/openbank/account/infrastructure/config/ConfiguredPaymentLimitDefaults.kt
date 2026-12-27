// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.config

import com.openbank.account.application.port.out.PaymentLimitDefaults
import com.openbank.account.domain.model.PaymentLimits
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional

/**
 * The bank's default limits, one `CURRENCY:perPayment:perDay` entry per account currency, separated
 * by commas. There is no built-in amount: unset means no currency has limits and every reservation
 * is refused. A malformed value stops the start, so a typing error cannot remove a limit unnoticed.
 */
@Startup
@ApplicationScoped
class ConfiguredPaymentLimitDefaults(
    @ConfigProperty(name = "openbank.account.payment-limits.defaults")
    configured: Optional<String>,
) : PaymentLimitDefaults {

    private val limits: Map<CurrencyCode, PaymentLimits> = parse(configured.orElse(""))

    override fun forCurrency(currency: CurrencyCode): PaymentLimits? = limits[currency]

    companion object {
        private const val FIELDS = 3

        // V49 stores reservations in NUMERIC(20,6). The daily cap bounds every accepted amount.
        private const val STORAGE_INTEGER_DIGITS = 14

        fun parse(value: String): Map<CurrencyCode, PaymentLimits> {
            if (value.isBlank()) return emptyMap()
            val entries = value.split(",").map { entry ->
                val fields = entry.split(":").map(String::trim)
                require(fields.size == FIELDS) {
                    "openbank.account.payment-limits.defaults: '$entry' is not CURRENCY:perPayment:perDay"
                }
                val (currency, perPayment, perDay) = fields
                val limits = PaymentLimits(Money.of(perPayment, currency), Money.of(perDay, currency))
                val daily = limits.perDay.amount
                require(daily.precision() - daily.scale() <= STORAGE_INTEGER_DIGITS) {
                    "daily payment limit exceeds reservation storage capacity"
                }
                CurrencyCode.of(currency) to limits
            }
            require(entries.map { it.first }.toSet().size == entries.size) {
                "openbank.account.payment-limits.defaults names a currency twice"
            }
            return entries.toMap()
        }
    }
}
