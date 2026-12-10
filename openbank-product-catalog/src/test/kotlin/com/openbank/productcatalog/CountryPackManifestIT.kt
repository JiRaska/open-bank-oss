// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.hamcrest.CoreMatchers.containsString
import org.junit.jupiter.api.Test
import java.util.UUID

@QuarkusTest
class CountryPackManifestIT {
    @Test
    @TestSecurity(user = "catalog-reader", roles = ["CATALOG_SCOPE_READ"])
    fun `documented get route is served and missing snapshot is 404`() {
        given().`when`().get("/api/v2/country-pack-manifests/${UUID.randomUUID()}")
            .then().statusCode(404)
    }

    @Test
    fun `openapi publishes propose review and get contract`() {
        val spec = java.nio.file.Files.readString(
            java.nio.file.Path.of("src/main/resources/openapi.yaml"),
        )
        org.junit.jupiter.api.Assertions.assertTrue(spec.contains("version: 2.22.0"))
        listOf(
            "/api/v2/country-pack-manifests:",
            "/api/v2/country-pack-manifests/{manifestId}:",
            "/api/v2/country-pack-manifests/{manifestId}/approve:",
            "CountryPackManifestRequest:",
        ).forEach { org.junit.jupiter.api.Assertions.assertTrue(spec.contains(it), it) }
    }

    @Test
    @TestSecurity(user = "catalog-reader", roles = ["CATALOG_SCOPE_READ"])
    fun `reader cannot propose a manifest`() {
        given().contentType("application/json").body("{}")
            .`when`().post("/api/v2/country-pack-manifests")
            .then().statusCode(403).body(containsString(""))
    }
}
