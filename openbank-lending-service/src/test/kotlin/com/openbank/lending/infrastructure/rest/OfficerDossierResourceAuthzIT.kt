// SPDX-License-Identifier: Apache-2.0
package com.openbank.lending.infrastructure.rest

import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.junit.jupiter.api.Test
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(
    PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_lending_it")],
)
class OfficerDossierResourceAuthzIT {
    private val path = "/api/v1/lending/applications/${UUID.randomUUID()}/officer-dossier"

    @Test
    fun `anonymous dossier read is 401`() {
        given().`when`().get(path).then().statusCode(401)
    }

    @Test
    @TestSecurity(user = "customer", roles = ["ROLE_CUSTOMER"])
    fun `customer dossier read is 403`() {
        given().`when`().get(path).then().statusCode(403)
    }

    @Test
    @TestSecurity(user = "officer", roles = ["ROLE_LENDING_OFFICER"])
    fun `authorized unknown application dossier is 404`() {
        given().`when`().get(path).then().statusCode(404)
    }

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_OPERATOR"])
    fun `existing synthetic reader can read the same authorized dossier`() {
        given().`when`().get(path).then().statusCode(404)
    }
}
