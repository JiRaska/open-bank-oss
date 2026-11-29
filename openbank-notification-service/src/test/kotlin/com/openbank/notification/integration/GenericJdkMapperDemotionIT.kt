// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.not
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test

class GenericJdkDemotionProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> =
        mapOf("openbank.api.errors.generic-jdk-mappers.demote" to "true")
}

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@TestProfile(GenericJdkDemotionProfile::class)
class GenericJdkMapperDemotionIT {

    @Inject
    lateinit var registry: MeterRegistry

    @Test
    fun `test-only opt-in demotes all three real HTTP responses`() {
        val cases = listOf(
            Triple("illegal-argument", "IllegalArgumentException", "an internal argument detail"),
            Triple("illegal-state", "IllegalStateException", "an internal invariant"),
            Triple("no-such-element", "NoSuchElementException", "an internal lookup detail"),
        )

        cases.forEach { (path, mapped, internalText) ->
            fun fired() = registry.find("openbank.api.generic_exception_mapper.fired")
                .tag("mapped", mapped).tag("thrown", mapped).tag("status", "500")
                .counters().sumOf { it.count() }
            val before = fired()

            given().`when`().get("/test/error-model/$path").then()
                .statusCode(500)
                .contentType("application/json")
                .body("status", equalTo(500))
                .body("code", equalTo("INTERNAL_ERROR"))
                .body("message", equalTo("Internal server error"))
                .body(not(containsString(internalText)))

            assertThat(fired()).isEqualTo(before + 1.0)
        }
    }
}
