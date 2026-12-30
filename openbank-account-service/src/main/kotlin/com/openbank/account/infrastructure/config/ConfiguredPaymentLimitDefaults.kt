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
 * A deployment selects currencies and may tighten either approved ceiling. The versioned policy
 * is an upper bound, never a fallback for missing configuration (ADR-0374 D5).
 */
@Startup
@ApplicationScoped
class ConfiguredPaymentLimitDefaults(
    @ConfigProperty(name = "openbank.account.payment-limits.defaults")
    configured: Optional<String>,
) : PaymentLimitDefaults {

    private val limits: Map<CurrencyCode, PaymentLimits> = parse(configured.orElse("")).also { requested ->
        if (requested.isNotEmpty()) {
            val ceilings = approvedCeilings()
            requested.forEach { (currency, limits) ->
                val allowed = requireNotNull(ceilings[currency]) { "No approved payment limits for ${currency.code}" }
                require(limits.perPayment <= allowed.perPayment && limits.perDay <= allowed.perDay) {
                    "Configured amounts exceed the approved payment limits for ${currency.code}"
                }
            }
        }
    }

    override fun forCurrency(currency: CurrencyCode): PaymentLimits? = limits[currency]

    companion object {
        private const val FIELDS = 3
        private const val CEILINGS = "/payment-limits/ceilings-v1.txt"

        private fun approvedCeilings(): Map<CurrencyCode, PaymentLimits> {
            val source = checkNotNull(ConfiguredPaymentLimitDefaults::class.java.getResourceAsStream(CEILINGS)) {
                "Missing approved payment limits"
            }
            return source.bufferedReader().use { parse(it.readText()) }
        }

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
