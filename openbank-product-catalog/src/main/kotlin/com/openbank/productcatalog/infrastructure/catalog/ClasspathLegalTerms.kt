// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import com.openbank.productcatalog.application.port.out.LegalTermsPort
import com.openbank.productcatalog.domain.catalog.JurisdictionPack
import com.openbank.productcatalog.domain.catalog.JurisdictionRequirement
import com.openbank.productcatalog.domain.catalog.LegalAttributeRule
import com.openbank.productcatalog.domain.catalog.LegalBinding
import com.openbank.productcatalog.domain.catalog.LegalPriceRule
import com.openbank.productcatalog.domain.catalog.PriceCadence
import com.openbank.productcatalog.domain.catalog.PriceRole
import com.openbank.productcatalog.domain.catalog.SchemaRef
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.Optional

/**
 * ADR-0405: legal bindings from each enabled pack's `pack.json`, and the jurisdiction packs bundled
 * into the image at build time from `openbank-libs/governance/legal-process` (see
 * `build.gradle.kts`; the copy is derived, never hand-edited).
 *
 * `@Startup` + parsing in the constructor: a malformed binding or a binding naming a pack file the
 * image does not carry is a build defect, so the pod must not become Ready with it.
 */
@Startup
@ApplicationScoped
class ClasspathLegalTerms(
    mapper: ObjectMapper,
    @ConfigProperty(name = "openbank.catalog.packs")
    enabledPacks: Optional<String>,
) : LegalTermsPort {
    private val packs: Map<String, JurisdictionPack> = loadPacks(mapper)
    private val bindings: Map<SchemaRef, LegalBinding> =
        enabledPacks.orElse("").split(',').map(String::trim).filter(String::isNotEmpty)
            .flatMap { loadBindings(mapper, it) }.toMap()

    override fun binding(schemaRef: SchemaRef): LegalBinding? = bindings[schemaRef]

    override fun pack(country: String): JurisdictionPack? = packs[country]

    private fun loadBindings(mapper: ObjectMapper, pack: String): List<Pair<SchemaRef, LegalBinding>> {
        val resource = "/catalog-packs/$pack/pack.json"
        val manifest = javaClass.getResourceAsStream(resource)?.use(mapper::readTree) ?: return emptyList()
        return manifest.path("schemas").mapNotNull { entry ->
            entry.get("legalBinding")?.let { node ->
                SchemaRef(entry.path("id").asText(), entry.path("version").asInt()) to parseBinding(node, resource)
            }
        }
    }

    private fun parseBinding(node: JsonNode, resource: String): LegalBinding {
        val required = node.path("requiredRequirement").asText()
        require(required.isNotBlank()) { "$resource: legalBinding.requiredRequirement is required" }
        return LegalBinding(
            requiredRequirement = required,
            priceRules = node.path("priceRules").values().map { rule ->
                LegalPriceRule(
                    requirement = rule.path("requirement").asText().also {
                        require(it.isNotBlank()) { "$resource: legalBinding price rule needs a requirement" }
                    },
                    forbidNonZeroRoles = rule.path("forbidNonZeroRoles").values().map {
                        PriceRole.valueOf(it.asText())
                    }.toSet()
                        .also { require(it.isNotEmpty()) { "$resource: legalBinding price rule forbids no role" } },
                    exemptCadences = rule.path("exemptCadences").values().map {
                        PriceCadence.valueOf(it.asText())
                    }.toSet(),
                )
            },
            terms = node.path("terms").values().map(JsonNode::asText),
            attributeRules = node.path("attributeRules").values().map { rule ->
                LegalAttributeRule(
                    list = rule.path("list").asText().also {
                        require(it.isNotBlank()) { "$resource: attribute rule needs a list" }
                    },
                    entry = rule.path("entry").asText().also {
                        require(it.isNotBlank()) { "$resource: attribute rule needs an entry" }
                    },
                    forbidTrue = rule.path("forbidTrue").values().map(JsonNode::asText).also {
                        require(it.isNotEmpty() && it.all { p -> p.startsWith("/") }) {
                            "$resource: attribute rule needs JSON pointers in forbidTrue"
                        }
                    },
                )
            },
            refusePublishInPackStates = node.path("refusePublishInPackStates").values().map(JsonNode::asText).toSet(),
        )
    }

    private fun loadPacks(mapper: ObjectMapper): Map<String, JurisdictionPack> {
        val manifest = javaClass.getResourceAsStream("$PACK_DIR/manifest.json")?.use(mapper::readTree)
            ?: return emptyMap()
        return manifest.path("packs").properties().asSequence().associate { (file, hash) ->
            val document = requireNotNull(javaClass.getResourceAsStream("$PACK_DIR/$file")) {
                "jurisdiction pack manifest names $file but the image does not carry it"
            }.use(mapper::readTree)
            val country = document.path("jurisdiction").asText()
            country to JurisdictionPack(
                country = country,
                revision = document.path("revision").asInt(),
                state = document.path("state").asText(),
                sha256 = hash.asText(),
                currency = document.path("currency").asText(),
                requirements = document.path("requirements").values().map { row ->
                    JurisdictionRequirement(
                        id = row.path("id").asText(),
                        provision = row.path("provision").asText(),
                        expected = row.path("expected").asText(),
                        deadline = row.get("deadline")?.takeIf { it.isObject }?.let { mapper.convertValue(it, MAP) },
                    )
                },
                parameters = document.path("parameters").values().map { mapper.convertValue(it, MAP) },
                lists = document.path("lists").associate { list ->
                    list.path("id").asText() to list.path("entries").values().map(JsonNode::asText)
                },
            )
        }
    }

    private companion object {
        const val PACK_DIR = "/legal-packs"
        val MAP = object : TypeReference<Map<String, Any?>>() {}
    }
}
