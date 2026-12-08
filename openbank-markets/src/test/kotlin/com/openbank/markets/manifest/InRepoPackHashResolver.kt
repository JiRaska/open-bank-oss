// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.markets.manifest

import com.openbank.libs.governed.ArtifactRef
import com.openbank.libs.lending.compliance.CompliancePackCompiler
import com.openbank.libs.lending.compliance.CompliancePackParser
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.ProductIrParser
import java.nio.file.Files
import java.nio.file.Path

/**
 * Resolves a reference against the artefacts SHIPPED in this repository, recomputing each with its
 * family's own code (ProductIrCanonical via [ProductIrParser], [CompliancePackCompiler]) — never with
 * `governed-rfc8785-v1`. Product IR revisions carry no version in the file, so the ref's version is
 * not checked for that family.
 */
class InRepoPackHashResolver(private val root: Path = Path.of("..")) : PackHashResolver {
    override fun resolve(ref: ArtifactRef): String? = when (ref.artifactType) {
        "product-ir" -> productIr(ref.id)
        "credit-compliance-pack" -> compliancePack(ref.id, ref.version)
        else -> null
    }

    private fun productIr(productCode: String): String? {
        val dir = root.resolve("openbank-products/ir")
        if (!Files.isDirectory(dir)) return null
        return Files.list(dir).use { files ->
            files.filter { it.toString().endsWith(".json") }
                .map { ProductIrParser.parse(Files.readString(it)) }
                .filter { it.productCode == productCode }
                .findFirst()
                .map { it.revisionHash }
                .orElse(null)
        }
    }

    private fun compliancePack(id: String, version: Int): String? {
        val file = root.resolve("openbank-lending-service/src/main/resources/compliance-packs/$id-v$version.json")
        if (!Files.isRegularFile(file)) return null

        @Suppress("UNCHECKED_CAST")
        val tree = IrJson.parse(Files.readString(file)) as Map<String, Any?>
        return CompliancePackCompiler.compile(CompliancePackParser.fromMap(tree)).contentHash
    }
}
