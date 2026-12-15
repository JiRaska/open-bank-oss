// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.markets.manifest

import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.product.ir.ProductIrParser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * End-to-end check of the SHIPPED market manifest against the artefacts it references, across
 * module boundaries: the manifest document as committed under `src/main/resources`, the product IR
 * revisions committed in `openbank-products/ir`, and the credit compliance packs shipped by
 * `openbank-lending-service`. [MarketManifestTest] proves the validator's rules with in-memory
 * artefacts; this IT proves the committed bill of materials still agrees with the real content
 * modules — the drift a single-module test run cannot see.
 *
 * Runs from the module dir (`tasks.test` workingDir = projectDir); the resolver roots at "..".
 */
class MarketManifestShippedArtifactIT {

    private val moduleDir: Path = Path.of(System.getProperty("user.dir"))
    private val repoRoot: Path = moduleDir.parent
    private val manifestPath: Path = moduleDir.resolve("src/main/resources/markets/cz-home-entity.cz.manifest.json")
    private val validator = MarketManifestValidator(resolver = InRepoPackHashResolver(repoRoot))

    private fun shipped(text: String = Files.readString(manifestPath)): GovernedArtifact<MarketManifest> {
        assertThat(manifestPath).describedAs("shipped manifest file").isRegularFile()
        val load = MarketManifestLoader.load(text)
        assertThat(load)
            .describedAs("shipped manifest %s loads", manifestPath)
            .isInstanceOf(ManifestLoad.Loaded::class.java)
        return (load as ManifestLoad.Loaded).artifact
    }

    /** Every product IR committed in openbank-products, keyed by productCode -> revisionHash. */
    private fun productIrsOnDisk(): Map<String, String> {
        val dir = repoRoot.resolve("openbank-products/ir")
        assertThat(dir).describedAs("product IR directory").isDirectory()
        return Files.list(dir).use { files ->
            files.filter { it.fileName.toString().endsWith(".json") }
                .map { ProductIrParser.parse(Files.readString(it)) }
                .toList()
        }.associate { it.productCode to it.revisionHash }
    }

    @Test
    fun `the shipped manifest validates and every referenced pack resolves to a real on-disk artefact`() {
        val artifact = shipped()
        val validation = validator.validate(artifact)
        assertThat(validation).isInstanceOf(ManifestValidation.Accepted::class.java)
        assertThat((validation as ManifestValidation.Accepted).unresolved)
            .describedAs("every pack must resolve against the in-repo artefacts")
            .isEmpty()

        val irs = productIrsOnDisk()
        artifact.payload.packs.forEach { ref ->
            when (ref.artifactType) {
                "product-ir" -> assertThat(irs[ref.id])
                    .describedAs(
                        "%s/%s@v%s must exist in openbank-products/ir with the pinned revisionHash",
                        ref.artifactType,
                        ref.id,
                        ref.version,
                    )
                    .isEqualTo(ref.contentHash)
                "credit-compliance-pack" -> {
                    val pack = repoRoot.resolve(
                        "openbank-lending-service/src/main/resources/compliance-packs/${ref.id}-v${ref.version}.json",
                    )
                    assertThat(pack)
                        .describedAs("compliance pack file for %s/%s@v%s", ref.artifactType, ref.id, ref.version)
                        .isRegularFile()
                }
                else -> error("unknown pack family '${ref.artifactType}'")
            }
        }
    }

    @Test
    fun `the shipped document itself is guarded - a moved pack pin is refused on both hashes`() {
        // The manifest byte on disk, one hex digit of a pack pin flipped: the payload (which
        // CONTAINS the packs, so its manifest contentHash moves too) no longer verifies, and
        // the pin no longer matches the artefact the content modules ship.
        val tampered = Files.readString(manifestPath).replace("54c3e", "54c3f")
        assertThat(tampered).isNotEqualTo(Files.readString(manifestPath))

        val validation = validator.validate(shipped(tampered))
        assertThat(validation).isInstanceOf(ManifestValidation.Refused::class.java)
        assertThat((validation as ManifestValidation.Refused).findings.map { it.refusal })
            .containsExactly(ManifestRefusal.CONTENT_HASH_MISMATCH, ManifestRefusal.REF_HASH_MISMATCH)
    }

    @Test
    fun `the shipped document itself is guarded - an edited payload is a content hash mismatch`() {
        val tampered = Files.readString(manifestPath).replace("\"hostCountry\": \"CZ\"", "\"hostCountry\": \"SK\"")
        assertThat(tampered).isNotEqualTo(Files.readString(manifestPath))

        val load = MarketManifestLoader.load(tampered)
        assertThat(load).isInstanceOf(ManifestLoad.Loaded::class.java)
        val validation = validator.validate((load as ManifestLoad.Loaded).artifact)
        assertThat(validation).isInstanceOf(ManifestValidation.Refused::class.java)
        assertThat((validation as ManifestValidation.Refused).findings.map { it.refusal })
            .containsExactly(ManifestRefusal.CONTENT_HASH_MISMATCH)
    }

    @Test
    fun `a tampered artefact in the referenced set is refused as a hash mismatch`(@TempDir tmp: Path) {
        val tamperedIrDir = tmp.resolve("openbank-products/ir")
        Files.createDirectories(tamperedIrDir)
        val source = repoRoot.resolve("openbank-products/ir/savings-fixed.json")
        // A rate change the parser still accepts — the revisionHash must move, not the parse fail.
        Files.writeString(
            tamperedIrDir.resolve("savings-fixed.json"),
            Files.readString(source).replace("0.0250", "0.0350"),
        )

        val validation = MarketManifestValidator(resolver = InRepoPackHashResolver(tmp)).validate(shipped())
        assertThat(validation).isInstanceOf(ManifestValidation.Refused::class.java)
        assertThat((validation as ManifestValidation.Refused).findings.map { it.refusal })
            .containsExactly(ManifestRefusal.REF_HASH_MISMATCH)
    }
}
