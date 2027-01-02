// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.product.ir.Action
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.domain.catalog.SchemaValidationResult
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Optional

/**
 * Loans with a product IR (ADR-0352) that [CatalogReferenceOfferingSeeder] creates as drafts. No file is
 * loaded unless `openbank.catalog.loan-definitions` names one.
 *
 * Validated in the constructor for the same reason as [DeclarativeDepositDefinitions]: the file ships in the
 * image, so a bad one stops the pod from starting instead of failing on every scheduler tick.
 */
@Startup
@ApplicationScoped
class DeclarativeLoanDefinitions(
    mapper: ObjectMapper,
    catalogJson: CatalogJson,
    validator: JsonSchemaCatalogValidator,
    @ConfigProperty(name = "openbank.catalog.loan-definitions")
    resource: Optional<String>,
) {
    val definitions: List<Definition> = resource.map { load(it, mapper, catalogJson, validator) }.orElse(emptyList())

    data class Definition(
        val code: String,
        val name: String,
        val effectiveDate: LocalDate,
        val attributes: JsonNode,
        /** Product IR document: the seeded draft can only be published through publish-ir. */
        val behaviour: JsonNode,
    ) {
        val effectiveFrom: Instant
            get() = effectiveDate.atStartOfDay().toInstant(ZoneOffset.UTC)

        /**
         * Lending takes the terms from the attributes and its shadow comparison takes the order from the IR.
         * Two sides that differ would only surface later, as divergence on a live loan.
         */
        internal fun validateBehaviour() {
            val ir = ProductIrParser.parse(behaviour.toString())
            require(ir.productCode == code) { "behaviour productCode '${ir.productCode}' is not the loan's code" }
            require(ir.currency == attributes.path("currency").asText()) {
                "behaviour currency ${ir.currency} contradicts the loan's currency"
            }
            val declared = attributes.path("allocationOrder").map(JsonNode::asText)
            val decided = ir.repayment?.allocationOrder?.map { it.name }
            require(decided == declared) { "behaviour allocation order $decided contradicts allocationOrder $declared" }
            require(ir.hooks[Hook.PRE_POSTING].orEmpty().count { it.action == Action.AllocateRepayment } == 1) {
                "behaviour must allocate a repayment in exactly one prePosting rule"
            }
        }
    }

    companion object {
        internal val LOAN_SCHEMA = SchemaRef("org.openbank.banking.loan", 3)

        private fun load(
            resource: String,
            mapper: ObjectMapper,
            catalogJson: CatalogJson,
            validator: JsonSchemaCatalogValidator,
        ): List<Definition> {
            val schema = read(mapper, "/catalog-packs/banking/loan-v${LOAN_SCHEMA.version}.schema.json")
            val document = read(mapper, resource)
            return parse(mapper, document, resource).onEach { definition ->
                try {
                    val attributes = catalogJson.toObject(definition.attributes)
                    val result = validator.validateBundled(LOAN_SCHEMA, schema, attributes)
                    if (result is SchemaValidationResult.Invalid) {
                        throw IllegalArgumentException(result.violations.joinToString { it.message })
                    }
                    definition.validateBehaviour()
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("loan ${definition.code} in $resource: ${e.message}", e)
                }
            }
        }

        private fun read(mapper: ObjectMapper, resource: String): JsonNode =
            requireNotNull(DeclarativeLoanDefinitions::class.java.getResourceAsStream(resource)) {
                "loan definitions resource is missing: $resource"
            }.use(mapper::readTree)

        internal fun parse(mapper: ObjectMapper, document: JsonNode, source: String): List<Definition> {
            require(document.isArray) { "loan definitions in $source must be an array" }
            val rows = document.mapIndexed { index, node ->
                runCatching { mapper.treeToValue(node, Definition::class.java) }.getOrElse { cause ->
                    throw IllegalArgumentException("loan definition #$index in $source is invalid", cause)
                }
            }
            val duplicates = rows.groupBy { it.code }.filterValues { it.size > 1 }.keys
            require(duplicates.isEmpty()) { "duplicate declarative loan code(s) in $source: $duplicates" }
            return rows
        }
    }
}
