// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.interest.integration

import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * A cold application exposes both Catalog cursor auth-response series at 0 before any Catalog
 * request: the series must not depend on the lazily created rest-client provider. Its own profile
 * forces a fresh application, so no other test's requests can have touched the counters.
 */
@QuarkusTest
@TestProfile(CatalogCursorResponseColdStartIT.ColdProfile::class)
class CatalogCursorResponseColdStartIT {
    @Inject
    lateinit var registry: MeterRegistry

    @Test
    fun `both status series exist at zero before any Catalog request`() {
        listOf("401", "403").forEach { status ->
            val counter = registry.find(METRIC).tag("status", status).counter()
            assertThat(counter).describedAs("series status=%s", status).isNotNull
            assertThat(counter!!.count()).isEqualTo(0.0)
        }
    }

    class ColdProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.flyway.migrate-at-start" to "false",
        )
    }

    private companion object {
        const val METRIC = "openbank.interest.catalog.cursor.auth.responses"
    }
}
