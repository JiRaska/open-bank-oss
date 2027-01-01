// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.integration

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.psd2.integration.PaymentUpstreams.Companion.STATE
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The real scheduler sends an approved payment although nobody reads its status (#15016). */
@QuarkusTest
@TestProfile(PaymentInitiationSweepIT.Profile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_psd2_sweep_it")],
)
@QuarkusTestResource(value = PaymentUpstreams::class, restrictToAnnotatedClass = true)
class PaymentInitiationSweepIT {

    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "authz.enforce" to "false",
            "openbank.psd2.payment-initiation.enabled" to "true",
            "openbank.psd2.payment-sweep.every" to "1s",
        )
    }

    @Test
    fun `an approved payment is sent without a status read`() {
        STATE.clear()
        given().header("X-TPP-ID", FakeTppRegistryRestClient.AUTHORIZED_TPP)
            .header("X-Request-ID", "${UUID.randomUUID()}").contentType("application/json")
            .body(PaymentUpstreams.order()).post("/v1/payments/domestic-cz").then().statusCode(201)
        STATE["decision"] = "APPROVED"

        val deadline = Instant.now() + Duration.ofSeconds(30)
        while ("rail.total" !in STATE && Instant.now() < deadline) Thread.sleep(200)

        assertThat(STATE["rail.total"]).isEqualTo("250.00")
    }
}
