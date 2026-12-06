// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0.

package com.openbank.libs.market

import java.util.UUID

/**
 * The consumed passport receipt owns this context; clients cannot choose it.
 *
 * [programmeId] is the partner programme the contract was distributed through (ADR-0394 D4).
 * `null` means DIRECT distribution by the licensed entity itself. It never means "unknown": a
 * context whose distribution cannot be established must not be built at all.
 */
data class BookingContext(
    val bankId: UUID,
    val establishmentId: UUID,
    val hostCountry: String,
    val mode: String,
    val programmeId: ProgrammeId?,
) {
    /** Direct distribution; keeps the pre-ADR-0394 constructor source and binary compatible. */
    constructor(bankId: UUID, establishmentId: UUID, hostCountry: String, mode: String) :
        this(bankId, establishmentId, hostCountry, mode, null)

    init {
        require(mode in setOf("FOS", "BRANCH"))
        MarketCountry(hostCountry)
        require(hostCountry != "CZ")
    }
}
