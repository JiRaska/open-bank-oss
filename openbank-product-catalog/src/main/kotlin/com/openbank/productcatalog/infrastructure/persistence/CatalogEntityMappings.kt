// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.openbank.productcatalog.domain.catalog.CatalogChangeEvent
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.SchemaRef
import io.vertx.core.json.JsonObject

internal fun ProductSpecification.toEntity() = CatalogSpecificationEntity().also {
    it.id = id
    it.code = code
    it.schemaId = schemaRef.id
    it.schemaVersion = schemaRef.version
    it.createdAt = createdAt
    it.revision = revision
}

internal fun CatalogSpecificationEntity.toDomain() = ProductSpecification(
    id = id,
    code = code,
    schemaRef = SchemaRef(schemaId, schemaVersion),
    createdAt = createdAt,
    revision = revision,
)

internal fun eventHeaders(event: CatalogChangeEvent): JsonObject = JsonObject(
    mapOf(
        "ce_specversion" to "1.0",
        "ce_id" to event.eventId.toString(),
        "ce_source" to "openbank-product-catalog",
        "ce_type" to event.eventType,
        "content-type" to "application/json",
    ),
)
