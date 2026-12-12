// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import java.util.UUID

/** Exact legal and commercial scope of a country-pack approval. */
data class MarketKey(
    val bankId: UUID,
    val establishmentId: UUID,
    val hostCountry: MarketCountry,
    val mode: PassportMode,
    val offeringId: UUID,
    val channel: String,
    val customerSegment: String,
) {
    init {
        require(channel.isNotBlank() && customerSegment.isNotBlank()) { "channel and customerSegment are required" }
    }
}
