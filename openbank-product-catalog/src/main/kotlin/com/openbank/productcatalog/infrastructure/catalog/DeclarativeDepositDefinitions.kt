// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.productcatalog.domain.catalog.PriceComponent
import com.openbank.productcatalog.infrastructure.persistence.BankV1CatalogMapping
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * The declarative deposit file, parsed and validated ONCE at boot.
 *
 * `@Startup` + validation in the constructor is the module's fail-fast convention for a
 * misconfiguration (`BankV1PackGuard`, `StandaloneIssuerGuard`): a malformed file stops the pod
 * from becoming Ready instead of making [CatalogReferenceOfferingSeeder] throw on every scheduler
 * tick while the pod reports healthy. The file ships in the image, so a bad one is a build defect,
 * never runtime data worth skipping past.
 */
@Startup
@ApplicationScoped
class DeclarativeDepositDefinitions(
    mapper: ObjectMapper,
    @ConfigProperty(
        name = "openbank.catalog.deposit-definitions",
        defaultValue = "/catalog-seeds/banking/deposits.json",
    )
    resource: String,
) {
    val definitions: List<Definition> = parse(
        mapper,
        requireNotNull(javaClass.getResourceAsStream(resource)) {
            "deposit definitions resource is missing: $resource"
        },
        resource,
    )

    data class Definition(
        val code: String,
        val name: String,
        val attributes: JsonNode,
        val prices: List<PriceComponent>,
        val effectiveDate: LocalDate,
    ) {
        val productId: UUID
            get() = BankV1CatalogMapping.declaredProductId(code)
        val effectiveFrom: Instant
            get() = effectiveDate.atStartOfDay().toInstant(ZoneOffset.UTC)

        init {
            require(code.isNotBlank()) { "declarative deposit code must not be blank" }
            require(name.isNotBlank()) { "declarative deposit $code must have a name" }
            require(attributes.path("productType").asText() == "SAVINGS") {
                "declarative deposit $code: only savings deposits are supported"
            }
            val interest = attributes.path("interest")
            require(interest.path("rateType").asText() == "FIXED") {
                "declarative deposit $code: only fixed interest is supported"
            }
            require(interest.path("annualRate").isTextual) {
                "declarative deposit $code: interest.annualRate must be a decimal string"
            }
            val rate = BankV1CatalogMapping.parseAnnualRate(interest.path("annualRate").asText())
            requireNotNull(rate) {
                "declarative deposit $code: interest.annualRate '${interest.path(
                    "annualRate",
                ).asText()}' is not a decimal"
            }
            require(rate.signum() >= 0) { "declarative deposit $code: interest.annualRate must not be negative" }
        }
    }

    companion object {
        internal fun parse(mapper: ObjectMapper, stream: InputStream, source: String): List<Definition> {
            val document = stream.use(mapper::readTree)
            require(document != null && document.isArray) { "deposit definitions in $source must be an array" }
            val rows = document.mapIndexed { index, node ->
                runCatching { mapper.treeToValue(node, Definition::class.java) }.getOrElse { cause ->
                    throw IllegalArgumentException(
                        "deposit definition #$index in $source is invalid: ${rootMessage(cause)}",
                        cause,
                    )
                }
            }
            val duplicates = rows.groupBy { it.code }.filterValues { it.size > 1 }.keys
            require(duplicates.isEmpty()) { "duplicate declarative deposit code(s) in $source: $duplicates" }
            return rows
        }

        private fun rootMessage(error: Throwable): String? {
            var current = error
            while (current.cause != null && current.cause !== current) current = current.cause!!
            return current.message
        }
    }
}
