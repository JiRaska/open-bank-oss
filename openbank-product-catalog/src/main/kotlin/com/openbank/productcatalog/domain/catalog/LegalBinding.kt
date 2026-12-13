// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.domain.catalog

import java.math.BigDecimal

/**
 * ADR-0405: a pack schema may bind its offerings to jurisdiction-pack requirements. The binding is
 * pack DATA (`pack.json: legalBinding`); this type only interprets it, so the kernel names no
 * country, product or statute.
 *
 * - [requiredRequirement]: every market country must have a jurisdiction pack that carries it, or
 *   the offering cannot be drafted or published for that market.
 * - [priceRules]: while a country's pack carries a rule's requirement, the revision's prices must
 *   obey it.
 * - [terms]: which pack requirements studio shows as the product's read-only statutory terms.
 */
data class LegalBinding(
    val requiredRequirement: String,
    val priceRules: List<LegalPriceRule> = emptyList(),
    /** Requirement ids shown read-only in studio; empty shows every requirement of the pack. */
    val terms: List<String> = emptyList(),
)

data class LegalPriceRule(
    val requirement: String,
    val forbidNonZeroRoles: Set<PriceRole>,
    val exemptCadences: Set<PriceCadence> = emptySet(),
)

/** One requirement row of a jurisdiction pack, as read-only legal terms. */
data class JurisdictionRequirement(
    val id: String,
    val provision: String?,
    val expected: String,
    val deadline: Map<String, Any?>?,
)

/** A jurisdiction pack as the catalog sees it: identity, version evidence and requirements. */
data class JurisdictionPack(
    val country: String,
    val revision: Int,
    val state: String,
    val sha256: String?,
    val currency: String?,
    val requirements: List<JurisdictionRequirement>,
    val parameters: List<Map<String, Any?>>,
) {
    fun requirement(id: String): JurisdictionRequirement? = requirements.firstOrNull { it.id == id }
}

/** The legal terms binding one offering: per market country, its pack (null when none ships). */
data class OfferingLegalTerms(
    val offeringId: java.util.UUID,
    val binding: LegalBinding,
    val jurisdictions: List<Pair<String, JurisdictionPack?>>,
)

/**
 * The violations of [binding] for an offering sold in [countries] with [prices]. Empty means the
 * revision may be written and published. A market with no countries cannot satisfy a binding:
 * a statutory product must name where the statute applies.
 */
fun LegalBinding.violations(
    countries: Set<String>,
    prices: List<PriceComponent>,
    packFor: (String) -> JurisdictionPack?,
): List<SchemaViolation> {
    if (countries.isEmpty()) {
        return listOf(
            SchemaViolation(
                instancePath = "/market/countries",
                schemaPath = "legalBinding/requiredRequirement",
                keyword = "legalBinding",
                message = "a legally bound offering must name its market countries",
            ),
        )
    }
    return countries.sorted().flatMap { country ->
        val pack = packFor(country)
        if (pack?.requirement(requiredRequirement) == null) {
            listOf(
                SchemaViolation(
                    instancePath = "/market/countries",
                    schemaPath = "legalBinding/requiredRequirement",
                    keyword = "legalBinding",
                    message = "jurisdiction pack for $country does not declare requirement $requiredRequirement" +
                        (pack?.let { " (pack revision ${it.revision})" } ?: " (no pack)"),
                ),
            )
        } else {
            priceRules.filter { pack.requirement(it.requirement) != null }.flatMap { rule ->
                prices.withIndex().filter { (_, price) -> rule.forbids(price) }.map { (index, price) ->
                    SchemaViolation(
                        instancePath = "/prices/$index",
                        schemaPath = "legalBinding/priceRules/${rule.requirement}",
                        keyword = "legalBinding",
                        message = "price ${price.code} is forbidden in $country by jurisdiction requirement " +
                            "${rule.requirement}" +
                            (pack.requirement(rule.requirement)?.provision?.let { " ($it)" } ?: ""),
                    )
                }
            }
        }
    }
}

/**
 * An AMOUNT component with no role (authored before #13230) is treated as a fee: an unclassified
 * charge is not proof of none.
 */
private fun LegalPriceRule.forbids(price: PriceComponent): Boolean = (
    price.role in forbidNonZeroRoles ||
        (price.role == null && price.kind == PriceKind.AMOUNT && PriceRole.FEE in forbidNonZeroRoles)
    ) &&
    price.cadence !in exemptCadences &&
    price.value.compareTo(BigDecimal.ZERO) != 0
