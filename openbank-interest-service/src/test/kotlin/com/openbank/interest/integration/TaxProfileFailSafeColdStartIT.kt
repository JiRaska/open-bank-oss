// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.interest.integration

import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * A cold application exposes the fail-safe tax-profile counter at 0 before any resolution. The
 * alert's `increase()` depends on it. Read from the scrape endpoint, so the exposed name is the one
 * the rule queries. Its own profile forces a fresh application.
 */
@QuarkusTest
@TestProfile(TaxProfileFailSafeColdStartIT.ColdProfile::class)
class TaxProfileFailSafeColdStartIT {

    @Test
    fun `the fail-safe counter is scraped at zero before any failure`() {
        val scrape = given().`when`().get("/q/metrics").then().statusCode(200).extract().asString()

        val samples = scrape.lines().filter { it.startsWith(SERIES) }
        assertThat(samples).describedAs("samples of %s", SERIES).hasSize(1)
        assertThat(samples.single().substringAfterLast(' ').toDouble()).isEqualTo(0.0)
    }

    class ColdProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.flyway.migrate-at-start" to "false",
        )
    }

    private companion object {
        const val SERIES = "openbank_interest_tax_profile_resolution_fail_safe_total"
    }
}
