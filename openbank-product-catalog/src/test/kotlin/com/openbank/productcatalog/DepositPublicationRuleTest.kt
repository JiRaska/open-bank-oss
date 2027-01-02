// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.productcatalog.domain.catalog.CatalogValue
import com.openbank.productcatalog.domain.catalog.LocalizedText
import com.openbank.productcatalog.domain.catalog.ProductOffering
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.RevisionContent
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.infrastructure.persistence.DepositPublicationRule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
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
    fun `a fixed rate deposit needs whole UTC days and the code of its specification`() {
        assertThat(paths(midnight)).isEmpty()
        assertThat(paths(midnight, Instant.parse("2026-02-01T00:00:00Z"))).isEmpty()
        assertThat(paths(null)).containsExactly("/effectiveFrom")
        assertThat(paths(afternoon)).containsExactly("/effectiveFrom")
        assertThat(paths(midnight, afternoon)).containsExactly("/effectiveTo")
        assertThat(paths(midnight, offeringCode = "SAVER_PROMO")).containsExactly("")
    }

    @Test
    fun `other products and deposits without a fixed rate keep their start`() {
        assertThat(paths(afternoon, rateType = "TIERED")).isEmpty()
        assertThat(paths(null, schema = SchemaRef("org.openbank.banking.deposit", 2), offeringCode = "OTHER")).isEmpty()
        assertThat(paths(null, schema = SchemaRef("org.openbank.banking.loan", 3), offeringCode = "OTHER")).isEmpty()
    }
}
