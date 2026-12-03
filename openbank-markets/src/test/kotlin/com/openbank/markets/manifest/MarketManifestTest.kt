// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.markets.manifest

import com.openbank.libs.governed.ArtifactRef
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.Rfc8785HashProfile
import com.openbank.libs.market.DistributionArrangement
import com.openbank.libs.market.OperatingModel
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class MarketManifestTest {

    private val exampleJson: String =
        checkNotNull(javaClass.getResourceAsStream("/markets/cz-home-entity.cz.manifest.json")) { "missing example" }
            .readBytes()
            .toString(Charsets.UTF_8)

    private val validator = MarketManifestValidator(resolver = InRepoPackHashResolver())

    private fun example(): GovernedArtifact<MarketManifest> =
        (MarketManifestLoader.load(exampleJson) as ManifestLoad.Loaded).artifact

    /** Re-seals a modified payload so only the refusal under test can fire. */
    private fun resealed(payload: MarketManifest): GovernedArtifact<MarketManifest> =
        example().copy(payload = payload, contentHash = Rfc8785HashProfile.hash(payload))

    private fun refusals(artifact: GovernedArtifact<MarketManifest>): List<ManifestRefusal> =
        when (val v = validator.validate(artifact)) {
            is ManifestValidation.Accepted -> emptyList()
            is ManifestValidation.Refused -> v.findings.map { it.refusal }
        }

    @Test
    fun `the CZ home example is accepted and every ref resolves in-repo`() {
        val v = validator.validate(example())
        assertThat(v).isInstanceOf(ManifestValidation.Accepted::class.java)
        assertThat((v as ManifestValidation.Accepted).unresolved).isEmpty()
    }

    @Test
    fun `golden content hash and envelope hash - the pack_set_digest - are pinned`() {
        val a = example()
        assertThat(Rfc8785HashProfile.hash(a.payload)).isEqualTo(EXAMPLE_CONTENT_HASH)
        assertThat(a.envelopeHash()).isEqualTo(EXAMPLE_ENVELOPE_HASH)
        assertThat((validator.validate(a) as ManifestValidation.Accepted).packSetDigest)
            .isEqualTo(EXAMPLE_ENVELOPE_HASH)
    }

    @Test
    fun `the manifest wraps referenced hashes verbatim and never rehashes them`() {
        val hashes = example().payload.packs.map { it.contentHash }
        assertThat(hashes).containsExactly(SAVINGS_FIXED, TERM_DEPOSIT, CZ_CONSUMER_CREDIT)
        assertThat(example().payload.packs.map { it.hashProfile }).doesNotContain(Rfc8785HashProfile.ID)
    }

    @Test
    fun `an unknown manifest hash profile is refused`() {
        assertThat(refusals(example().copy(hashProfile = "sha256-raw-v0")))
            .containsExactly(ManifestRefusal.UNKNOWN_HASH_PROFILE)
    }

    @Test
    fun `an unknown pack hash profile is refused`() {
        val p = example().payload
        val bad = p.copy(packs = p.packs.dropLast(1) + p.packs.last().copy(hashProfile = "pipe-sha256-v9"))
        assertThat(refusals(resealed(bad))).containsExactly(ManifestRefusal.UNKNOWN_HASH_PROFILE)
    }

    @Test
    fun `a tampered payload is refused by its content hash`() {
        val a = example()
        assertThat(refusals(a.copy(payload = a.payload.copy(hostCountry = "SK"))))
            .containsExactly(ManifestRefusal.CONTENT_HASH_MISMATCH)
    }

    @Test
    fun `a duplicate ref is refused`() {
        val p = example().payload
        assertThat(refusals(resealed(p.copy(packs = p.packs + p.packs.first()))))
            .contains(ManifestRefusal.DUPLICATE_REF)
    }

    @Test
    fun `two versions of one pack are refused as a duplicate`() {
        val p = example().payload
        val other = p.packs.last().copy(version = 2)
        assertThat(refusals(resealed(p.copy(packs = p.packs + other)))).contains(ManifestRefusal.DUPLICATE_REF)
    }

    @Test
    fun `a ref whose contentHash mismatches the in-repo artefact is refused`() {
        val p = example().payload
        val wrong = p.packs.first().copy(contentHash = "0".repeat(64))
        assertThat(refusals(resealed(p.copy(packs = listOf(wrong) + p.packs.drop(1)))))
            .containsExactly(ManifestRefusal.REF_HASH_MISMATCH)
    }

    @Test
    fun `an unresolvable ref is accepted but reported unresolved`() {
        val p = example().payload
        val foreign = ArtifactRef("kyb-country-pack", "cz", 1, "1".repeat(64), Rfc8785HashProfile.ID)
        val v = validator.validate(resealed(p.copy(packs = p.packs + foreign)))
        assertThat((v as ManifestValidation.Accepted).unresolved).containsExactly(foreign)
    }

    @Test
    fun `a later layer widening an operating model is refused`() {
        val p = example().payload
        val widened = p.layers.last().copy(operatingModels = setOf(OperatingModel.HOME, OperatingModel.BRANCH))
        val overlay = LayerAxes(MarketLayer.OPERATING_MODEL, widened.operatingModels, widened.distributionArrangements)
        assertThat(
            refusals(resealed(p.copy(layers = p.layers + overlay))),
        ).containsExactly(ManifestRefusal.AXES_WIDENED)
    }

    @Test
    fun `a later layer widening a distribution arrangement is refused`() {
        val p = example().payload
        val overlay = LayerAxes(
            MarketLayer.DISTRIBUTION,
            setOf(OperatingModel.HOME),
            setOf(DistributionArrangement.DIRECT, DistributionArrangement.TIED_AGENT),
        )
        assertThat(
            refusals(resealed(p.copy(layers = p.layers + overlay))),
        ).containsExactly(ManifestRefusal.AXES_WIDENED)
    }

    @Test
    fun `narrowing to an equal or smaller set is accepted`() {
        val p = example().payload
        val same = LayerAxes(MarketLayer.PROGRAMME, setOf(OperatingModel.HOME), setOf(DistributionArrangement.DIRECT))
        assertThat(refusals(resealed(p.copy(layers = p.layers + same)))).isEmpty()
    }

    @Test
    fun `layers out of D2 order are refused`() {
        val p = example().payload
        assertThat(
            refusals(resealed(p.copy(layers = p.layers.reversed()))),
        ).containsExactly(ManifestRefusal.LAYER_ORDER)
    }

    @Test
    fun `a wrong artifact type is refused`() {
        assertThat(refusals(example().copy(artifactType = "product-ir")))
            .containsExactly(ManifestRefusal.WRONG_ARTIFACT_TYPE)
    }

    @Test
    fun `the loader refuses unknown members, unknown enums and duplicate keys`() {
        val unknownMember = exampleJson.replaceFirst("\"entityRef\"", "\"script\": \"x\", \"entityRef\"")
        val unknownEnum = exampleJson.replaceFirst("\"DIRECT\"]\n      }", "\"FRANCHISE\"]\n      }")
        val duplicateKey = exampleJson.replaceFirst("\"version\": 1,", "\"version\": 1, \"version\": 1,")
        listOf(unknownMember, unknownEnum, duplicateKey).forEach {
            assertThat(it).isNotEqualTo(exampleJson)
            val load = MarketManifestLoader.load(it)
            assertThat(load).isInstanceOf(ManifestLoad.Refused::class.java)
            assertThat((load as ManifestLoad.Refused).finding.refusal).isEqualTo(ManifestRefusal.MALFORMED)
        }
    }

    private companion object {
        const val SAVINGS_FIXED = "7110400e90dab544d4e97858225e6240b8a61b888d2c14c09d1d50effa854c3e"
        const val TERM_DEPOSIT = "a2de3c95e2fa45fb96bdc5236ecee29899d308dfa39df81f0c42a49a2cab52df"
        const val CZ_CONSUMER_CREDIT = "3a3056ca0bb254d76883607ae7f4c1878d0e656daad9fe0bdd2a1b7e66dde9df"
        const val EXAMPLE_CONTENT_HASH = "d25fdd87bdd51d7c344c25b8114e7224d02e0916825c7adfdf80eb827ca68c05"
        const val EXAMPLE_ENVELOPE_HASH = "5a77d88aba45759f2f307afa58a15adb9fa30737173b27aa3ee9a011ca611fab"
    }
}
