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
 * - [attributeRules]: while a country's pack list carries an entry, the named boolean attributes
 *   must not be true.
 * - [refusePublishInPackStates]: a revision cannot be PUBLISHED for a market whose pack is in one
 *   of these states (a design-state pack is not law the bank may sell against yet).
 * - [terms]: which pack requirements studio shows as the product's read-only statutory terms.
 */
data class LegalBinding(
    val requiredRequirement: String,
    val priceRules: List<LegalPriceRule> = emptyList(),
    /** Requirement ids shown read-only in studio; empty shows every requirement of the pack. */
    val terms: List<String> = emptyList(),
    val attributeRules: List<LegalAttributeRule> = emptyList(),
    val refusePublishInPackStates: Set<String> = emptySet(),
)

/** While the pack's [list] carries [entry], every attribute at a JSON pointer in [forbidTrue] must not be true. */
data class LegalAttributeRule(val list: String, val entry: String, val forbidTrue: List<String>)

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
    /** Pack `lists`, id to entries. */
    val lists: Map<String, List<String>> = emptyMap(),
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
    attributes: CatalogValue.ObjectValue = CatalogValue.ObjectValue(emptyMap()),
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
            attributeViolations(country, pack, attributes) +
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

private const val CAPABILITY_ATTRIBUTE = "capability"
private const val LEGAL_CAPABILITY_PREFIX = "legal."

/**
 * Fail closed (ADR-0405 D4): for a schema with NO legal binding, content that declares a statutory
 * `legal.*` capability is a violation. A revision on a renamed, retired or unknown schema id would
 * otherwise skip every fee, credit and market check.
 */
fun unboundCapabilityViolations(schemaRef: SchemaRef, attributes: CatalogValue.ObjectValue): List<SchemaViolation> {
    val capability = (attributes.values[CAPABILITY_ATTRIBUTE] as? CatalogValue.TextValue)?.value ?: return emptyList()
    if (!capability.startsWith(LEGAL_CAPABILITY_PREFIX)) return emptyList()
    return listOf(
        SchemaViolation(
            "/attributes/$CAPABILITY_ATTRIBUTE",
            "#/legalBinding",
            "legalBinding",
            "capability $capability requires a legally bound schema; ${schemaRef.id} v${schemaRef.version} has none",
        ),
    )
}

/** Publish-only violations: a market country whose pack state refuses publication. */
fun LegalBinding.publishViolations(
    countries: Set<String>,
    packFor: (String) -> JurisdictionPack?,
): List<SchemaViolation> = countries.sorted().mapNotNull { country ->
    packFor(country)?.takeIf { it.state in refusePublishInPackStates }?.let { pack ->
        SchemaViolation(
            instancePath = "/market/countries",
            schemaPath = "legalBinding/refusePublishInPackStates",
            keyword = "legalBinding",
            message = "jurisdiction pack for $country is in state ${pack.state} (revision ${pack.revision}); " +
                "a legally bound revision cannot be published against it",
        )
    }
}

private fun LegalBinding.attributeViolations(
    country: String,
    pack: JurisdictionPack,
    attributes: CatalogValue.ObjectValue,
): List<SchemaViolation> = attributeRules.filter { pack.lists[it.list]?.contains(it.entry) == true }.flatMap { rule ->
    rule.forbidTrue.filter { attributes.at(it) == CatalogValue.BooleanValue(true) }.map { pointer ->
        SchemaViolation(
            instancePath = "/attributes$pointer",
            schemaPath = "legalBinding/attributeRules/${rule.list}",
            keyword = "legalBinding",
            message = "attribute $pointer must not be true in $country: jurisdiction list ${rule.list} " +
                "carries ${rule.entry} (pack revision ${pack.revision})",
        )
    }
}

private fun CatalogValue.ObjectValue.at(pointer: String): CatalogValue? {
    var node: CatalogValue? = this
    for (key in pointer.removePrefix("/").split('/')) node = (node as? CatalogValue.ObjectValue)?.values?.get(key)
    return node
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
