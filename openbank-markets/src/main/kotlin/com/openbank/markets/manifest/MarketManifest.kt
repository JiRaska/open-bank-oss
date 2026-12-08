// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.markets.manifest

import com.openbank.libs.governed.ArtifactRef
import com.openbank.libs.governed.GovernedPayload
import com.openbank.libs.market.DistributionArrangement
import com.openbank.libs.market.OperatingModel

/**
 * One rule layer of ADR-0394 D2, in its fixed order. A later layer may only narrow an earlier one.
 */
enum class MarketLayer { PLATFORM, HOME, HOST, OPERATING_MODEL, DISTRIBUTION, PROGRAMME }

/**
 * The offering axes a layer permits (ADR-0394 D1 vocabulary from `openbank-libs-market`). Purely
 * declarative data: the validator only compares sets, it evaluates nothing.
 */
data class LayerAxes(
    val layer: MarketLayer,
    val operatingModels: Set<OperatingModel>,
    val distributionArrangements: Set<DistributionArrangement>,
) {
    fun canonicalValue(): Map<String, Any?> = mapOf(
        "layer" to layer.name,
        "operatingModels" to operatingModels.map { it.name }.sorted(),
        "distributionArrangements" to distributionArrangements.map { it.name }.sorted(),
    )
}

/**
 * A market manifest: the bill of materials for ONE licensed entity in ONE host market
 * (ADR-0394 D7). It carries no domain rules; it pins the signed domain packs it relies on by
 * [ArtifactRef] (their own `contentHash` under their own `hashProfile`, never recomputed here) and
 * the axes each layer narrows to. Its `envelopeHash` is the grant's `pack_set_digest`.
 *
 * [entityRef] is an opaque public reference, never an institution identifier (D7 "Content module").
 */
data class MarketManifest(
    val entityRef: String,
    val homeCountry: String,
    val hostCountry: String,
    val layers: List<LayerAxes>,
    val packs: List<ArtifactRef>,
) : GovernedPayload {
    override fun canonicalValue(): Any = mapOf(
        "entityRef" to entityRef,
        "homeCountry" to homeCountry,
        "hostCountry" to hostCountry,
        "layers" to layers.map { it.canonicalValue() },
        "packs" to packs.map { it.canonicalValue() },
    )

    companion object {
        const val ARTIFACT_TYPE = "market-manifest"
    }
}
