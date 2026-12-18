// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.domain.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** ADR-0405: the pack-declared binding, interpreted without any country or product in kernel code. */
class LegalBindingTest {
    private val binding = LegalBinding(
        requiredRequirement = "link",
        priceRules = listOf(LegalPriceRule("no-fees", setOf(PriceRole.FEE), setOf(PriceCadence.USAGE))),
    )
    private val feeFreePack = pack("AA", "link", "no-fees")
    private val linkOnlyPack = pack("BB", "link")
    private val unrelatedPack = pack("CC", "something-else")
    private val packs = listOf(feeFreePack, linkOnlyPack, unrelatedPack).associateBy { it.country }

    @Test
    fun `a legal capability under a schema with no binding is refused, other capabilities are not`() {
        val unbound = SchemaRef("org.openbank.banking.protected-account", 1)
        fun attrs(capability: String?) = CatalogValue.ObjectValue(
            capability?.let { mapOf("capability" to CatalogValue.TextValue(it)) } ?: emptyMap(),
        )

        assertThat(unboundCapabilityViolations(unbound, attrs("legal.protected-account")))
            .singleElement()
            .satisfies({
                assertThat(it.instancePath).isEqualTo("/attributes/capability")
                assertThat(it.message).contains("requires a legally bound schema")
            })
        assertThat(unboundCapabilityViolations(unbound, attrs("retail.savings"))).isEmpty()
        assertThat(unboundCapabilityViolations(unbound, attrs(null))).isEmpty()
    }

    @Test
    fun `a fee-free product with no prices is accepted`() {
        assertThat(binding.violations(setOf("AA"), emptyList(), packs::get)).isEmpty()
    }

    @Test
    fun `a monthly maintenance fee is rejected where the pack declares the fee requirement`() {
        val violations = binding.violations(
            setOf("AA"),
            listOf(fee("MAINTENANCE", "49", PriceCadence.MONTHLY)),
            packs::get,
        )
        assertThat(violations).singleElement().satisfies({
            assertThat(it.instancePath).isEqualTo("/prices/0")
            assertThat(it.message).contains("no-fees").contains("AA")
        })
    }

    @Test
    fun `an establishment fee is rejected`() {
        assertThat(binding.violations(setOf("AA"), listOf(fee("OPENING", "100", PriceCadence.ONCE)), packs::get))
            .hasSize(1)
    }

    @Test
    fun `a zero fee and an exempt usage fee are accepted`() {
        val prices = listOf(fee("MAINTENANCE", "0.00", PriceCadence.MONTHLY), fee("ATM", "20", PriceCadence.USAGE))
        assertThat(binding.violations(setOf("AA"), prices, packs::get)).isEmpty()
    }

    @Test
    fun `an unclassified amount counts as a fee but a rate does not`() {
        val legacy = fee("LEGACY", "10", PriceCadence.MONTHLY).copy(role = null)
        val rate = PriceComponent("RATE", PriceKind.RATE, BigDecimal("0.5"), null, "percent", PriceCadence.ANNUALLY)
        assertThat(binding.violations(setOf("AA"), listOf(legacy, rate), packs::get))
            .extracting<String> { it.instancePath }.containsExactly("/prices/0")
    }

    @Test
    fun `a fee is allowed where the pack carries the product but not the fee requirement`() {
        assertThat(binding.violations(setOf("BB"), listOf(fee("MAINTENANCE", "49", PriceCadence.MONTHLY)), packs::get))
            .isEmpty()
    }

    @Test
    fun `a market whose pack does not declare the product is refused`() {
        assertThat(binding.violations(setOf("CC"), emptyList(), packs::get)).singleElement()
            .satisfies({ assertThat(it.message).contains("does not declare requirement link") })
    }

    @Test
    fun `a market with no pack at all is refused`() {
        assertThat(binding.violations(setOf("ZZ"), emptyList(), packs::get)).singleElement()
            .satisfies({ assertThat(it.message).contains("(no pack)") })
    }

    @Test
    fun `an offering with no market countries is refused`() {
        assertThat(binding.violations(emptySet(), emptyList(), packs::get)).hasSize(1)
    }

    @Test
    fun `every offending market is reported`() {
        assertThat(binding.violations(setOf("AA", "CC"), listOf(fee("M", "1", PriceCadence.MONTHLY)), packs::get))
            .hasSize(2)
    }

    private fun fee(code: String, value: String, cadence: PriceCadence) = PriceComponent(
        code = code,
        kind = PriceKind.AMOUNT,
        value = BigDecimal(value),
        currency = "CZK",
        unit = "CZK",
        cadence = cadence,
        role = PriceRole.FEE,
    )

    private val creditRule = binding.copy(
        attributeRules = listOf(LegalAttributeRule("credit", "forbidden", listOf("/features/overdraft"))),
        refusePublishInPackStates = setOf("design"),
    )

    private fun features(overdraft: Boolean, card: Boolean = true) = CatalogValue.ObjectValue(
        mapOf(
            "features" to CatalogValue.ObjectValue(
                mapOf(
                    "overdraft" to CatalogValue.BooleanValue(overdraft),
                    "debitCard" to CatalogValue.BooleanValue(card),
                ),
            ),
        ),
    )

    @Test
    fun `an overdraft is rejected where the pack list forbids credit facilities, a debit card is not`() {
        val forbidding = mapOf("AA" to feeFreePack.copy(lists = mapOf("credit" to listOf("forbidden"))))
        assertThat(creditRule.violations(setOf("AA"), emptyList(), forbidding::get, features(overdraft = true)))
            .singleElement().satisfies({
                assertThat(it.instancePath).isEqualTo("/attributes/features/overdraft")
                assertThat(it.message).contains("credit").contains("AA")
            })
        assertThat(
            creditRule.violations(setOf("AA"), emptyList(), forbidding::get, features(overdraft = false)),
        ).isEmpty()
    }

    @Test
    fun `a pack without the list entry does not constrain the attribute`() {
        assertThat(creditRule.violations(setOf("AA"), emptyList(), packs::get, features(overdraft = true))).isEmpty()
    }

    @Test
    fun `publication is refused while a market pack is in a refused state, and allowed once approved`() {
        assertThat(creditRule.publishViolations(setOf("AA"), packs::get)).singleElement().satisfies({
            assertThat(it.message).contains("state design")
        })
        val approved = mapOf("AA" to feeFreePack.copy(state = "approved"))
        assertThat(creditRule.publishViolations(setOf("AA"), approved::get)).isEmpty()
    }

    private fun pack(country: String, vararg requirements: String) = JurisdictionPack(
        country = country,
        revision = 1,
        state = "design",
        sha256 = null,
        currency = null,
        requirements = requirements.map { JurisdictionRequirement(it, null, "expected", null) },
        parameters = emptyList(),
    )
}
