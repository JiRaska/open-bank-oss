// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

/** Content addressed by one exact market scope and an order-independent set of pack references. */
data class CountryPackManifest(
    val market: MarketKey,
    val packs: List<PackReference>,
    val content: Map<String, Any?>,
    val envelope: CountryPackEnvelope,
) {
    init {
        require(packs.map { it.packId to it.version }.distinct().size == packs.size) { "duplicate pack reference" }
    }

    fun digest(): String = CanonicalPackHash.digest(this)
}
