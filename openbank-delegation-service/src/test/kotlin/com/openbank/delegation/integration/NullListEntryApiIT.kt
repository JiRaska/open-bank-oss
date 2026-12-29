// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Jackson puts a JSON `null` into a Kotlin `Set<T>` or `List<T>` although the type forbids it, so
 * the null has to be refused while the body is read. Only real HTTP goes through that step (#19337).
 */
@QuarkusTest
@QuarkusTestResource(BusinessSigningApiIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class NullListEntryApiIT {
    private val party = UUID.randomUUID()

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_API"])
    fun `a null capability in a delegation preview or offer is a 400`() {
        assertBadRequest("/api/v1/delegations/preview", draft())
        assertBadRequest("/api/v1/delegations", draft(""","grantScaSessionId":"${UUID.randomUUID()}""""))
    }

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_OPERATOR"])
    fun `a null payee in a spending mandate is a 400`() {
        val response = request("""{"currency":"CZK","payeePolicy":"LISTED_PAYEES","listedPayeeIbans":[null]}""")
            .put("/api/v1/delegations/mcp/grants/${UUID.randomUUID()}/spending-mandate")
        assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(BAD_REQUEST)
    }

    private fun draft(extra: String = "") =
        """{"grantorPartyId":"$party","granteePartyId":"${UUID.randomUUID()}","resourceType":"ACCOUNT",
            "resourceId":"${UUID.randomUUID()}","capabilities":["ACCOUNT_READ_BALANCES",null]$extra}"""

    private fun assertBadRequest(path: String, body: String) {
        val response = request(body).post(path)
        assertThat(response.statusCode).describedAs("$path: ${response.body.asString()}").isEqualTo(BAD_REQUEST)
    }

    private fun request(body: String) = RestAssured.given().contentType(ContentType.JSON)
        .header("X-Customer-Party-Id", party.toString())
        .body(body)

    private companion object {
        const val BAD_REQUEST = 400
    }
}
