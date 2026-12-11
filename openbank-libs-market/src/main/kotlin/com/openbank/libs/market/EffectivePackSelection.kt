// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

/** A selection usable only when its complete market and pack scope matches exactly. */
data class EffectivePackSelection(val market: MarketKey, val packs: List<PackReference>) {
    fun requireExactScope(market: MarketKey, packs: List<PackReference>) {
        require(
            this.market == market &&
                this.packs.distinct().size == this.packs.size &&
                packs.distinct().size == packs.size &&
                this.packs.size == packs.size &&
                this.packs.toSet() == packs.toSet(),
        ) { "pack scope does not match exactly" }
    }
}
