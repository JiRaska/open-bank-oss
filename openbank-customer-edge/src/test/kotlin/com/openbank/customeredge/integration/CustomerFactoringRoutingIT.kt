// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge.integration

import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.junit.jupiter.api.Test
import java.util.UUID

@QuarkusTest
class CustomerFactoringRoutingIT {
    private val business = UUID.randomUUID().toString()

    @Test
    fun `anonymous read is refused`() {
        given().header("X-Acting-For", business).get(PATH).then().statusCode(401)
    }

    @Test
    @TestSecurity(user = "operator:factoring", roles = ["ROLE_OPERATOR"])
    fun `the customer route rejects staff`() {
        given().header("X-Acting-For", business).get(PATH).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "customer:factoring", roles = ["ROLE_CUSTOMER"])
    fun `a customer role and an asserted profile cannot turn on product access`() {
        given().get(PATH).then().statusCode(403)
        given().header("X-Acting-For", business).get(PATH).then().statusCode(403)
    }

    private companion object {
        const val PATH = "/customer/v1/business/factoring/receivables"
    }
}
