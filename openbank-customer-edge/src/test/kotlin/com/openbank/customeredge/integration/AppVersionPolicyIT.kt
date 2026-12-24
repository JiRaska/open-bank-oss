// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.AppVersionPolicy
import com.openbank.libs.testing.openapi.OpenApiWireValidator
import io.quarkus.arc.Arc
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import jakarta.enterprise.context.ApplicationScoped
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder

private const val VERSION_POLICY = "/customer/v1/app/version-policy"

private fun assertConformsToSpec(body: String) {
    assertThat(OpenApiWireValidator().violations(body, "/app/version-policy")).isEmpty()
}

/** The route over real HTTP without a token, with the configuration every environment starts from. */
@QuarkusTest
class AppVersionPolicyIT {

    @Test
    fun `without a token and without configuration no version is refused`() {
        val body = given().get(VERSION_POLICY).then()
            .statusCode(200)
            .contentType("application/json")
            .header("Cache-Control", "public, max-age=300")
            .extract().asString()

        assertThat(ObjectMapper().readTree(body)).isEqualTo(ObjectMapper().readTree("""{"ios":{},"android":{}}"""))
        assertConformsToSpec(body)
    }

    @Test
    fun `only this one route becomes public`() {
        given().get("/customer/v1/capabilities").then().statusCode(401)
        given().get("/customer/v1/app").then().statusCode(404)
        given().get("$VERSION_POLICY/ios").then().statusCode(404)
    }
}

class RaisedMinimumProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> = mapOf(
        "openbank.edge.app-version-policy.ios.minimum-version" to "1.4.0",
        "openbank.edge.app-version-policy.ios.latest-version" to "1.10.2",
        "openbank.edge.app-version-policy.ios.store-url" to "https://apps.example/openbank",
        "openbank.edge.app-version-policy.android.minimum-version" to "2.0.0",
        "openbank.edge.app-version-policy.android.latest-version" to "2.0.0",
    )
}

@QuarkusTest
@TestProfile(RaisedMinimumProfile::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class AppVersionPolicyConfiguredIT {

    /** Runs before any request: a lazy bean would not exist yet, and a wrong value would pass startup. */
    @Test
    @Order(1)
    fun `the policy is read at startup and not by the first request`() {
        val container = Arc.container()
        val bean = container.instance(AppVersionPolicy::class.java).bean
        assertThat(container.getActiveContext(ApplicationScoped::class.java).get(bean)).isNotNull()
    }

    @Test
    @Order(2)
    fun `the configured values are published per platform`() {
        val body = given().get(VERSION_POLICY).then().statusCode(200).extract().asString()

        assertThat(ObjectMapper().readTree(body)).isEqualTo(
            ObjectMapper().readTree(
                """{"ios":{"minimumVersion":"1.4.0","latestVersion":"1.10.2",
                    "storeUrl":"https://apps.example/openbank"},"android":{"minimumVersion":"2.0.0","latestVersion":"2.0.0"}}""",
            ),
        )
        assertConformsToSpec(body)
    }
}
