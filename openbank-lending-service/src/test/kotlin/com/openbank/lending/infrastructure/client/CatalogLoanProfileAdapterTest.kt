// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.lending.infrastructure.client

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.lending.domain.model.ProductIrIdentity
import com.openbank.lending.domain.model.ProductIrPin
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.market.MarketCountry
import com.openbank.libs.product.ir.RepaymentComponent
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

class CatalogLoanProfileAdapterTest {
    private val offeringId = UUID.fromString("10000000-0000-0000-0000-000000000011")

    @Test
    fun `published loan revision yields exact catalog terms`() {
        val profile = revision().toProfile(offeringId)

        assertThat(profile.currency).isEqualTo("EUR")
        assertThat(profile.nominalAnnualRate).isEqualByComparingTo("0.0699")
        assertThat(profile.method).isEqualTo(AmortizationMethod.ANNUITY)
        assertThat(profile.minPrincipal).isEqualByComparingTo("1000")
        assertThat(profile.maxPrincipal).isEqualByComparingTo("50000")
        assertThat(profile.snapshot.revisionId).isEqualTo(UUID.fromString("20000000-0000-0000-0000-000000000011"))
    }

    @Test
    fun `client supplied numeric encoding is rejected before it reaches money math`() {
        val malformed = revision(rate = "1e3")

        assertThatThrownBy { malformed.toProfile(offeringId) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("canonical decimal")
    }

    @Test
    fun `the published allocation order is pinned with the revision`() {
        assertThat(revision().toProfile(offeringId).snapshot.allocationOrder)
            .containsExactly(RepaymentComponent.INTEREST, RepaymentComponent.PRINCIPAL)
    }

    @Test
    fun `a revision without a usable allocation order is not lent on`() {
        listOf(
            "",
            ""","allocationOrder":[]""",
            ""","allocationOrder":"INTEREST"""",
            ""","allocationOrder":["INTEREST","INTEREST"]""",
            ""","allocationOrder":["INTEREST","OTHER"]""",
        ).forEach { order ->
            assertThatThrownBy { revision(order = order).toProfile(offeringId) }
                .describedAs(order).isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `the signed IR identity is pinned, a revision without IR is not the same as an unknown one`() {
        fun json(text: String) = jacksonObjectMapper().readTree(text)
        val hash = "d".repeat(64)
        val behaviour = json("""{"productCode":"LOAN","irVersion":2}""")
        val signature = json("""{"revisionHash":"$hash"}""")
        fun pin(ir: JsonNode?, sig: JsonNode?, number: Long? = 7) = revision().let {
            it.copy(content = it.content.copy(behaviour = ir), irSignature = sig, number = number)
        }.toProfile(offeringId).snapshot.productIr

        assertThat(pin(behaviour, signature)?.identity)
            .isEqualTo(ProductIrIdentity("LOAN", revision().id, 7, 2, hash))
        assertThat(pin(null, null)).isEqualTo(ProductIrPin.NO_IR)
        assertThat(pin(json("null"), null)).isEqualTo(ProductIrPin.NO_IR)
        // Published with IR, but the identity is not complete: its own state, and the loan is still priced.
        assertThat(pin(behaviour, null)).isEqualTo(ProductIrPin.INCOMPLETE)
        assertThat(pin(behaviour, json("""{"revisionHash":"short"}"""))).isEqualTo(ProductIrPin.INCOMPLETE)
        assertThat(pin(behaviour, signature, number = null)).isEqualTo(ProductIrPin.INCOMPLETE)
        assertThat(pin(json("""{"irVersion":2}"""), signature)).isEqualTo(ProductIrPin.INCOMPLETE)
    }

    @Test
    fun `published catalog countries are validated and carried into lending policy`() {
        val profile = revision().copy(marketCountries = setOf("SK")).toProfile(offeringId)
        val markets = checkNotNull(profile.markets)
        assertThat(markets.includes(MarketCountry("SK"))).isTrue()
        assertThat(markets.includes(MarketCountry("CZ"))).isFalse()
        assertThat(revision().toProfile(offeringId).markets).isNull()

        assertThatThrownBy { revision().copy(marketCountries = setOf("ZZ")).toProfile(offeringId) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun revision(
        rate: String = "0.0699",
        order: String = ""","allocationOrder":["INTEREST","PRINCIPAL"]""",
    ): CatalogLoanRevisionResponse {
        val attributes = jacksonObjectMapper().readTree(
            """{"currency":"EUR","tenorMonths":60,"amortizationMethod":"ANNUITY","nominalAnnualRate":"$rate","minPrincipalAmount":"1000","maxPrincipalAmount":"50000"$order}""",
        )
        return CatalogLoanRevisionResponse(
            id = UUID.fromString("20000000-0000-0000-0000-000000000011"),
            offeringId = offeringId,
            schemaRef = CatalogLoanSchemaRefResponse("org.openbank.banking.loan", 2),
            state = "PUBLISHED",
            content = CatalogLoanRevisionContentResponse(attributes),
            contentHash = "a".repeat(64),
        )
    }
}
