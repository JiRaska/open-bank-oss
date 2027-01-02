// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.openbank.productcatalog.domain.catalog.CatalogValue
import com.openbank.productcatalog.domain.catalog.LocalizedText
import com.openbank.productcatalog.domain.catalog.PriceComponent
import com.openbank.productcatalog.domain.catalog.ProductOffering
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.RevisionContent
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.infrastructure.catalog.CatalogJson
import com.openbank.productcatalog.infrastructure.catalog.DeclarativeDepositDefinitions
import com.openbank.productcatalog.infrastructure.persistence.DepositPublicationRule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

class DepositPublicationRuleTest {
    private val midnight = Instant.parse("2026-01-01T00:00:00Z")
    private val afternoon = Instant.parse("2026-01-01T14:07:00Z")

    private fun paths(
        from: Instant?,
        to: Instant? = null,
        schema: SchemaRef = SchemaRef("org.openbank.banking.deposit", 3),
        offeringCode: String = "SAVER",
        rateType: String = "FIXED",
    ): List<String> {
        val specification = ProductSpecification(code = "SAVER", schemaRef = schema, createdAt = Instant.EPOCH)
        val offering = ProductOffering(specificationId = specification.id, code = offeringCode)
        val interest = CatalogValue.ObjectValue(mapOf("rateType" to CatalogValue.TextValue(rateType)))
        val draft = ProductRevision(
            offeringId = offering.id,
            number = 1,
            schemaRef = schema,
            content = RevisionContent(
                name = LocalizedText(mapOf("en" to "Saver")),
                attributes = CatalogValue.ObjectValue(mapOf("interest" to interest)),
            ),
            effectiveFrom = from,
            effectiveTo = to,
            makerId = "maker",
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )
        return DepositPublicationRule().violations(specification, offering, draft).map { it.instancePath }
    }

    @Test
    fun `a deposit needs whole UTC days and the code of its specification`() {
        assertThat(paths(midnight)).isEmpty()
        assertThat(paths(midnight, Instant.parse("2026-02-01T00:00:00Z"))).isEmpty()
        assertThat(paths(null)).containsExactly("/effectiveFrom")
        assertThat(paths(afternoon)).containsExactly("/effectiveFrom")
        assertThat(paths(midnight, afternoon)).containsExactly("/effectiveTo")
        assertThat(paths(afternoon, rateType = "TIERED")).containsExactly("/effectiveFrom")
        assertThat(paths(midnight, offeringCode = "SAVER_PROMO")).containsExactly("")
    }

    @Test
    fun `other products keep their start`() {
        assertThat(paths(null, schema = SchemaRef("org.openbank.banking.deposit", 2), offeringCode = "OTHER")).isEmpty()
        assertThat(paths(null, schema = SchemaRef("org.openbank.banking.loan", 3), offeringCode = "OTHER")).isEmpty()
    }

    @Test
    fun `every price says what it is and a fee is in the currency of the deposit`() {
        assertThat(contentPaths { it }).isEmpty()
        assertThat(contentPaths { it.copy(behaviour = null) }).isEmpty()
        assertThat(contentPaths { it.copy(behaviour = null).withFee { fee -> fee.copy(role = null) } })
            .containsExactly("/prices/0/role")
        assertThat(contentPaths { it.copy(behaviour = null).withFee { fee -> fee.copy(currency = "EUR") } })
            .containsExactly("/prices/0/currency")
    }

    @Test
    fun `the product IR charges the same fees as the prices`() {
        assertThat(contentPaths { it.withFee { fee -> fee.copy(value = BigDecimal("50")) } })
            .containsExactly("/behaviour/fees")
        assertThat(contentPaths { it.copy(prices = emptyList()) }).containsExactly("/behaviour/fees")
    }

    @Test
    fun `a rate interest cannot store is refused`() {
        fun withRate(rate: String) = contentPaths {
            val interest = it.attributes.values.getValue("interest") as CatalogValue.ObjectValue
            val changed = CatalogValue.ObjectValue(interest.values + ("annualRate" to CatalogValue.TextValue(rate)))
            it.copy(
                behaviour = null,
                attributes = CatalogValue.ObjectValue(it.attributes.values + ("interest" to changed)),
            )
        }
        assertThat(withRate("99.999999999999999999")).isEmpty()
        assertThat(withRate("100")).containsExactly("/interest/annualRate")
        assertThat(withRate("0.0000000000000000001")).containsExactly("/interest/annualRate")
    }

    private fun RevisionContent.withFee(change: (PriceComponent) -> PriceComponent) = copy(prices = prices.map(change))

    /** The paths refused for the shipped fee-bearing deposit after [change]. */
    private fun contentPaths(change: (RevisionContent) -> RevisionContent): List<String> {
        val mapper = ObjectMapper().findAndRegisterModules().registerKotlinModule()
        val catalogJson = CatalogJson(mapper)
        val seed = checkNotNull(javaClass.getResourceAsStream("/catalog-seeds/banking/deposits-sandbox.json"))
        val deposit = DeclarativeDepositDefinitions.parse(mapper, seed, "deposits-sandbox.json")
            .single { it.code == "FEE_DEPOSIT_SBX_IR_CZK" }
        val schema = SchemaRef("org.openbank.banking.deposit", 3)
        val specification = ProductSpecification(code = deposit.code, schemaRef = schema, createdAt = Instant.EPOCH)
        val offering = ProductOffering(specificationId = specification.id, code = deposit.code)
        val content = RevisionContent(
            name = LocalizedText(mapOf("en" to deposit.name)),
            attributes = catalogJson.toObject(deposit.attributes),
            prices = deposit.prices,
            behaviour = catalogJson.toObject(checkNotNull(deposit.behaviour)),
        )
        val draft = ProductRevision(
            offeringId = offering.id,
            number = 1,
            schemaRef = schema,
            content = change(content),
            effectiveFrom = midnight,
            makerId = "maker",
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )
        return DepositPublicationRule().violations(specification, offering, draft).map { it.instancePath }
    }
}
