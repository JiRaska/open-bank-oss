// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.libs.market.CanonicalPackHash
import com.openbank.libs.market.CountryPackConformanceFixtures
import com.openbank.libs.market.CountryPackSnapshots
import com.openbank.libs.market.MarketCountry
import com.openbank.libs.market.MarketKey
import com.openbank.libs.market.PassportMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

/** Account consumes the same canonical country-pack conformance fixture as product-catalog. */
class CountryPackConformanceTest {
    @Test
    fun `account accepts the shared canonical snapshot and its governed digest`() {
        val market = MarketKey(
            UUID.fromString("00000000-0000-0000-0000-000000000101"),
            UUID.fromString("00000000-0000-0000-0000-000000000102"),
            MarketCountry("SK"),
            PassportMode.FOS,
            UUID.fromString("00000000-0000-0000-0000-000000000103"),
            "WEB",
            "RETAIL",
        )
        val fixture = CountryPackConformanceFixtures.manifest(market)
        val snapshot = String(CanonicalPackHash.canonicalBytes(fixture), Charsets.UTF_8)

        val consumed = CountryPackSnapshots.parse(snapshot)

        assertEquals(fixture, consumed)
        assertEquals(fixture.digest(), consumed.digest())
    }
}
