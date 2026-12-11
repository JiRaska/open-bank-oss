// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.productcatalog.domain.catalog.CatalogValue
import com.openbank.productcatalog.domain.catalog.EligibilityOperator
import com.openbank.productcatalog.domain.catalog.EligibilityRule
import com.openbank.productcatalog.domain.catalog.LocalizedText
import com.openbank.productcatalog.domain.catalog.OfferingRelationship
import com.openbank.productcatalog.domain.catalog.PriceCadence
import com.openbank.productcatalog.domain.catalog.PriceComponent
import com.openbank.productcatalog.domain.catalog.PriceKind
import com.openbank.productcatalog.domain.catalog.PriceRole
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.RelationshipKind
import com.openbank.productcatalog.domain.catalog.RevisionContent
import com.openbank.productcatalog.domain.catalog.TaxTreatment
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal
import java.security.MessageDigest

@ApplicationScoped
class CatalogJson(private val mapper: ObjectMapper) {
    fun toValue(node: JsonNode): CatalogValue = when {
        node.isNull -> CatalogValue.NullValue
        node.isBoolean -> CatalogValue.BooleanValue(node.booleanValue())
        node.isTextual -> CatalogValue.TextValue(node.textValue())
        node.isNumber -> CatalogValue.DecimalValue(node.decimalValue())
        node.isArray -> CatalogValue.ArrayValue(node.map(::toValue))
        node.isObject -> CatalogValue.ObjectValue(node.properties().associate { it.key to toValue(it.value) })
        else -> error("unsupported JSON node type ${node.nodeType}")
    }

    fun toObject(node: JsonNode): CatalogValue.ObjectValue = toValue(node) as? CatalogValue.ObjectValue
        ?: throw IllegalArgumentException("attributes must be a JSON object")

    fun toNode(value: CatalogValue): JsonNode = when (value) {
        CatalogValue.NullValue -> mapper.nodeFactory.nullNode()
        is CatalogValue.BooleanValue -> mapper.nodeFactory.booleanNode(value.value)
        is CatalogValue.TextValue -> mapper.nodeFactory.textNode(value.value)
        is CatalogValue.DecimalValue -> mapper.nodeFactory.numberNode(value.value)
        is CatalogValue.ArrayValue -> mapper.createArrayNode().also { array ->
            value.values.forEach { array.add(toNode(it)) }
        }
        is CatalogValue.ObjectValue -> mapper.createObjectNode().also { objectNode ->
            value.values.toSortedMap().forEach { (key, child) -> objectNode.set<JsonNode>(key, toNode(child)) }
        }
    }

    fun canonicalBytes(node: JsonNode): ByteArray = mapper.writeValueAsBytes(canonical(node))

    fun sha256(node: JsonNode): String = MessageDigest.getInstance("SHA-256")
        .digest(canonicalBytes(node))
        .joinToString("") { "%02x".format(it) }

    /**
     * Approval binds the complete authored revision, including its schema and effective interval, and its
     * business revision [ProductRevision.number] (#18049).
     *
     * [legacy] selects the form computed before #18049, whose `revisionNumber` carried the optimistic-lock
     * [ProductRevision.revision] instead. It is kept, never rehashed (ADR-0394 D7), because the digest is
     * persisted twice: in every `revision_role_approvals.digest` an approver gave, and frozen in
     * `catalog_revisions.approval_digest` at publication. A published revision keeps the digest it was frozen
     * with, and a draft whose approvals were collected under the legacy form keeps collecting and verifying
     * under it (`PostgresGenericCatalogRepository.approvalDigestFor`), so no approval given before the fix
     * stops verifying. New drafts use the current form only.
     */
    fun approvalDigest(revision: ProductRevision, legacy: Boolean = false): String = sha256(
        mapper.createObjectNode().apply {
            put("offeringId", revision.offeringId.toString())
            put("revisionId", revision.id.toString())
            put("revisionNumber", if (legacy) revision.revision else revision.number)
            put("schemaId", revision.schemaRef.id)
            put("schemaVersion", revision.schemaRef.version)
            put("effectiveFrom", revision.effectiveFrom?.toString())
            put("effectiveTo", revision.effectiveTo?.toString())
            set<JsonNode>("content", toContentNode(revision.content))
        },
    )

    fun toContentNode(content: RevisionContent): ObjectNode = mapper.createObjectNode().apply {
        set<JsonNode>("name", mapper.valueToTree(content.name.values))
        content.description?.let { set<JsonNode>("description", mapper.valueToTree(it.values)) }
        set<JsonNode>("attributes", toNode(content.attributes))
        set<JsonNode>(
            "prices",
            mapper.valueToTree(
                content.prices.map { price ->
                    // `role` is emitted only when present, so a revision authored before #13230 hashes and
                    // approves exactly as it did when it was published.
                    listOfNotNull(price.role?.let { "role" to it.name }).toMap() + mapOf(
                        "code" to price.code,
                        "kind" to price.kind.name,
                        "value" to price.value.toPlainString(),
                        "currency" to price.currency,
                        "unit" to price.unit,
                        "cadence" to price.cadence.name,
                        "taxTreatment" to price.taxTreatment.name,
                        "effectiveFrom" to price.effectiveFrom,
                        "effectiveTo" to price.effectiveTo,
                    )
                },
            ),
        )
        set<JsonNode>("eligibility", mapper.valueToTree(content.eligibility.map(::eligibilityToMap)))
        set<JsonNode>("relationships", mapper.valueToTree(content.relationships))
        set<JsonNode>("documentCodes", mapper.valueToTree(content.documentCodes))
        // Part of the content node, so contentHash and approvalDigest cover the behaviour too (ADR-0352 §7).
        content.behaviour?.let { set<JsonNode>("behaviour", toNode(it)) }
    }

    fun toContent(node: JsonNode): RevisionContent = RevisionContent(
        name = LocalizedText(mapper.convertValue(node.get("name"), MAP_TYPE)),
        description = node.get("description")?.let { LocalizedText(mapper.convertValue(it, MAP_TYPE)) },
        attributes = toObject(node.get("attributes")),
        prices = node.get("prices")?.map {
            PriceComponent(
                code = it.get("code").asText(),
                kind = PriceKind.valueOf(it.get("kind").asText()),
                value = it.get("value").asText().toBigDecimal(),
                currency = it.get("currency")?.takeUnless(JsonNode::isNull)?.asText(),
                unit = it.get("unit").asText(),
                cadence = PriceCadence.valueOf(it.get("cadence").asText()),
                taxTreatment = TaxTreatment.valueOf(it.get("taxTreatment").asText()),
                effectiveFrom = it.get("effectiveFrom")?.takeUnless(JsonNode::isNull)?.let { value ->
                    java.time.Instant.parse(value.asText())
                },
                effectiveTo = it.get("effectiveTo")?.takeUnless(JsonNode::isNull)?.let { value ->
                    java.time.Instant.parse(value.asText())
                },
                role = it.get("role")?.takeUnless(JsonNode::isNull)?.let { value -> PriceRole.valueOf(value.asText()) },
            )
        }.orEmpty(),
        eligibility = node.get("eligibility")?.map {
            EligibilityRule(
                field = it.get("field").asText(),
                operator = EligibilityOperator.valueOf(it.get("operator").asText()),
                expected = toValue(it.get("expected")),
                explanation = LocalizedText(mapper.convertValue(it.get("explanation"), MAP_TYPE)),
            )
        }.orEmpty(),
        relationships = node.get("relationships")?.map {
            OfferingRelationship(
                kind = RelationshipKind.valueOf(it.get("kind").asText()),
                targetOfferingId = java.util.UUID.fromString(it.get("targetOfferingId").asText()),
            )
        }.orEmpty(),
        documentCodes = node.get("documentCodes")?.map(JsonNode::asText).orEmpty(),
        behaviour = node.get("behaviour")?.takeUnless(JsonNode::isNull)?.let(::toObject),
    )

    private fun eligibilityToMap(rule: EligibilityRule): Map<String, Any> = mapOf(
        "field" to rule.field,
        "operator" to rule.operator.name,
        "expected" to toNode(rule.expected),
        "explanation" to rule.explanation.values,
    )

    private fun canonical(node: JsonNode): JsonNode = when {
        node.isObject -> mapper.createObjectNode().also { result: ObjectNode ->
            node.fieldNames().asSequence().toList().sorted().forEach { key ->
                result.set<JsonNode>(key, canonical(node.get(key)))
            }
        }
        node.isArray -> mapper.createArrayNode().also { result: ArrayNode ->
            node.forEach { result.add(canonical(it)) }
        }
        node.isNumber -> mapper.nodeFactory.numberNode(BigDecimal(node.asText()))
        else -> node.deepCopy()
    }

    private companion object {
        val MAP_TYPE = mapperType()

        fun mapperType(): com.fasterxml.jackson.databind.JavaType =
            ObjectMapper().typeFactory.constructMapType(Map::class.java, String::class.java, String::class.java)
    }
}
