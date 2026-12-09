// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import io.quarkus.jackson.JsonMapperBuilderCustomizer
import jakarta.inject.Singleton
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/**
 * Preserve arbitrary-precision JSON numbers before they enter the framework-free catalog algebra, and
 * refuse duplicate object keys: Jackson otherwise keeps the last one, while the product IR parser
 * (`obp lint`) rejects the document, so a last-wins body could lint and save an IR the CLI refuses.
 */
@Singleton
class CatalogObjectMapperCustomizer : JsonMapperBuilderCustomizer {
    override fun customize(builder: JsonMapper.Builder) {
        builder.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        builder.enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
        builder.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
    }
}
