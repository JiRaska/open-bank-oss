// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import com.openbank.productcatalog.domain.catalog.CatalogSchema
import com.openbank.productcatalog.domain.catalog.CatalogSchemaValidator
import com.openbank.productcatalog.domain.catalog.CatalogValue
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.domain.catalog.SchemaValidationResult
import com.openbank.productcatalog.domain.catalog.SchemaViolation
import jakarta.enterprise.context.ApplicationScoped
import tools.jackson.databind.JsonNode
import java.util.concurrent.ConcurrentHashMap

@ApplicationScoped
class JsonSchemaCatalogValidator(private val catalogJson: CatalogJson, private val profile: CatalogSchemaProfile) :
    CatalogSchemaValidator {
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    private val schemaMapper = com.fasterxml.jackson.databind.ObjectMapper()
    private val schemas = ConcurrentHashMap<String, com.networknt.schema.JsonSchema>()
    private val config = com.networknt.schema.SchemaValidatorsConfig.builder()
        .typeLoose(false)
        .failFast(false)
        .formatAssertionsEnabled(true)
        .cacheRefs(true)
        .build()

    override fun validate(schema: CatalogSchema, attributes: CatalogValue.ObjectValue): SchemaValidationResult =
        validate(schema.ref, catalogJson.toNode(schema.document), schema.sha256, attributes)

    /** Validate against a trusted pack document without registering anything. */
    internal fun validateBundled(
        ref: SchemaRef,
        document: JsonNode,
        attributes: CatalogValue.ObjectValue,
    ): SchemaValidationResult = validate(ref, document, catalogJson.sha256(document), attributes)

    private fun validate(
        ref: SchemaRef,
        document: JsonNode,
        sha256: String,
        attributes: CatalogValue.ObjectValue,
    ): SchemaValidationResult {
        val instance = catalogJson.toNode(attributes)
        profile.requireValid(document, "urn:catalog-schema:${ref.id}:${ref.version}")
        profile.requireValidInstance(instance)
        val compiled = schemas.computeIfAbsent(sha256) {
            factory.getSchema(schemaMapper.readTree(document.toString()), config)
        }
        val messages = compiled.validate(schemaMapper.readTree(instance.toString()))
            .sortedWith(compareBy({ it.instanceLocation.toString() }, { it.code }, { it.message }))
            .take(MAX_VIOLATIONS)
        if (messages.isEmpty()) return SchemaValidationResult.Valid
        return SchemaValidationResult.Invalid(
            messages.map {
                SchemaViolation(
                    instancePath = it.instanceLocation.toString(),
                    schemaPath = it.evaluationPath.toString(),
                    keyword = it.code,
                    message = it.message,
                )
            },
        )
    }

    private companion object {
        const val MAX_VIOLATIONS = 100
    }
}
