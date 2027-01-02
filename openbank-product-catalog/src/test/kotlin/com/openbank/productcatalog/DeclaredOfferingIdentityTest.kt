// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.productcatalog.application.CatalogValidationException
import com.openbank.productcatalog.domain.catalog.CatalogValue
import com.openbank.productcatalog.domain.catalog.LocalizedText
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.RevisionContent
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.infrastructure.persistence.BankV1CatalogMapping
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class DeclaredOfferingIdentityTest {
    @Test
    fun `a deposit is recognised by its schema and not by how its id was made`() {
        val seeded = ProductSpecification(
            id = UUID.fromString("e1237e4f-b065-3bf3-a579-d3f98893a9f2"),
            code = "DECLARATIVE_SAVINGS_TEST",
            schemaRef = SchemaRef("org.openbank.banking.deposit", 3),
            createdAt = Instant.EPOCH,
        )
        val authored = seeded.copy(id = UUID.fromString("f1237e4f-b065-4bf3-a579-d3f98893a9f2"))
        val olderSchema = authored.copy(schemaRef = SchemaRef("org.openbank.banking.deposit", 2))
        val loan = authored.copy(schemaRef = SchemaRef("org.openbank.banking.loan", 3))

        assertThat(BankV1CatalogMapping.DeclaredOffering.matchesDeclaredSpecification(seeded)).isTrue()
        assertThat(BankV1CatalogMapping.DeclaredOffering.matchesDeclaredSpecification(authored)).isTrue()
        assertThat(BankV1CatalogMapping.DeclaredOffering.matchesDeclaredSpecification(olderSchema)).isFalse()
        assertThat(BankV1CatalogMapping.DeclaredOffering.matchesDeclaredSpecification(loan)).isFalse()
    }

    private fun revision(rate: CatalogValue?, names: Map<String, String> = mapOf("en" to "Fixed saver")) =
        ProductRevision(
            offeringId = UUID.randomUUID(),
            number = 1,
            schemaRef = SchemaRef("org.openbank.banking.deposit", 3),
            content = RevisionContent(
                name = LocalizedText(names),
                attributes = CatalogValue.ObjectValue(
                    buildMap {
                        put("currency", CatalogValue.TextValue("EUR"))
                        put("productType", CatalogValue.TextValue("SAVINGS"))
                        put(
                            "interest",
                            CatalogValue.ObjectValue(
                                buildMap {
                                    put("rateType", CatalogValue.TextValue("FIXED"))
                                    rate?.let { put("annualRate", it) }
                                },
                            ),
                        )
                    },
                ),
            ),
            makerId = "maker",
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )

    private fun product(rate: CatalogValue?, names: Map<String, String> = mapOf("en" to "Fixed saver")) =
        BankV1CatalogMapping.DeclaredOffering.declaredProduct(UUID.randomUUID(), "FIXED_SAVER", revision(rate, names))

    @Test
    fun `an exact decimal rate is carried through`() {
        assertThat(product(CatalogValue.TextValue("0.025"))!!.baseRate).isEqualTo(0.025)
        assertThat(product(CatalogValue.DecimalValue("0.0300".toBigDecimal()))!!.baseRate).isEqualTo(0.03)
    }

    @Test
    fun `a malformed rate is a validation error, not a silent not-found`() {
        listOf("abc", "", "NaN", "Infinity", "1e400", "0x1p3", " 0.02").forEach { raw ->
            assertThatThrownBy { product(CatalogValue.TextValue(raw)) }
                .`as`("annualRate '%s'", raw)
                .isInstanceOf(CatalogValidationException::class.java)
                .satisfies({ error ->
                    assertThat((error as CatalogValidationException).violations.single().instancePath)
                        .isEqualTo("/interest/annualRate")
                })
        }
        assertThatThrownBy { product(null) }.isInstanceOf(CatalogValidationException::class.java)
    }

    @Test
    fun `a decimal outside the finite v1 rate range is rejected after exact parsing`() {
        val tooLargeForDouble = "9".repeat(400)

        assertThatThrownBy { product(CatalogValue.TextValue(tooLargeForDouble)) }
            .isInstanceOf(CatalogValidationException::class.java)
            .satisfies({ error ->
                assertThat((error as CatalogValidationException).violations.single().message)
                    .contains("finite v1 range")
            })
        assertThatThrownBy { product(CatalogValue.DecimalValue(tooLargeForDouble.toBigDecimal())) }
            .isInstanceOf(CatalogValidationException::class.java)
            .satisfies({ error ->
                assertThat((error as CatalogValidationException).violations.single().message)
                    .contains("finite v1 range")
            })
    }

    @Test
    fun `a name without an en locale falls back to another locale instead of failing`() {
        assertThat(product(CatalogValue.TextValue("0.01"), mapOf("cs" to "Spořicí"))!!.name).isEqualTo("Spořicí")
    }

    @Test
    fun `an empty name cannot reach the mapping because LocalizedText rejects it`() {
        assertThatThrownBy { LocalizedText(emptyMap()) }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
