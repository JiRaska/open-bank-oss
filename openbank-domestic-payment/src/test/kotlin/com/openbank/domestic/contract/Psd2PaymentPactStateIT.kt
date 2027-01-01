// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.contract

import com.openbank.domestic.integration.DomesticPaymentOutboxAtomicityIT
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.junit.jupiter.api.Test
import javax.sql.DataSource

/**
 * The pact state of [Psd2PaymentPactFixture] on its own, in the setup of the provider replay classes: the debtor
 * account has to resolve, which [BoundCreatePactProfile] provides.
 */
@QuarkusTest
@TestProfile(BoundCreatePactProfile::class)
@QuarkusTestResource(DomesticPaymentOutboxAtomicityIT.NoDispatchInMemoryKafkaResource::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_domestic_payment_it")],
)
class Psd2PaymentPactStateIT {
    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(user = "pact-verifier", roles = ["ROLE_API", "ROLE_OPERATOR"])
    fun `the pact state creates its payment as psd2-service, whoever the test runs as`() {
        Psd2PaymentPactFixture.seedPayment(dataSource)
        given().get("/api/v1/domestic-payments/${Psd2PaymentPactFixture.paymentId}").then().statusCode(200)
    }
}
