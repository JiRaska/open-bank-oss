// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.integration

import com.fasterxml.jackson.databind.ObjectMapper
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

private const val PAYER = "11111111-1111-4111-8111-111111111111"
private const val PAYER_ACCOUNT = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val SPENT = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"

/**
 * #15759 with the switch at its default (off): the SCA refusals of the SEPA routes are the exact
 * bodies an app released before the payee verification already handles, with no added field.
 */
@QuarkusTest
@QuarkusTestResource(BusinessApprovalStubs::class, restrictToAnnotatedClass = true)
@TestSecurity(user = "customer:$PAYER", roles = ["ROLE_CUSTOMER"])
@OidcSecurity(claims = [Claim(key = "party_id", value = PAYER)])
class PayeeVerificationSwitchedOffIT {
    private val json = ObjectMapper()

    @BeforeEach
    fun stubs() {
        BusinessApprovalStubs.reset()
        BusinessApprovalStubs.stub("GET", "/api/v1/parties/$PAYER", body = """{"legalName":"Jana"}""")
        BusinessApprovalStubs.stub(
            "GET",
            "/api/v1/accounts/$PAYER_ACCOUNT",
            body = """{"id":"$PAYER_ACCOUNT","partyId":"$PAYER","accountNumber":"CZ6508000000192000145399"}""",
        )
        BusinessApprovalStubs.stub(
            "POST",
            "/api/v1/sca/challenges/$SPENT/consume",
            409,
            """{"code":"SCA_NOT_AUTHORISED"}""",
        )
    }

    private fun pay(route: String, challenge: String?): Pair<Int, String> {
        val request = given().contentType("application/json").header("Idempotency-Key", "idem-1").body(
            """{"debtorAccountId":"$PAYER_ACCOUNT","amount":"120.00","currency":"EUR",
                "creditorIban":"DE89370400440532013000","creditorName":"Erika Mustermann"}""",
        )
        challenge?.let { request.header("X-SCA-Challenge-Id", it) }
        val response = request.post("/customer/v1/$route").then().extract()
        return response.statusCode() to response.asString()
    }

    @ParameterizedTest
    @ValueSource(strings = ["sepa-payments", "sepa-instant"])
    fun `the two SCA refusals keep their exact bodies`(route: String) {
        val (missing, required) = pay(route, challenge = null)
        assertThat(missing).isEqualTo(403)
        assertThat(json.readTree(required)).isEqualTo(
            json.readTree("""{"error":"Strong customer authentication required","code":"SCA_REQUIRED"}"""),
        )
        val (refused, rejected) = pay(route, SPENT)
        assertThat(refused).isEqualTo(403)
        assertThat(json.readTree(rejected)).isEqualTo(
            json.readTree("""{"error":"Strong customer authentication failed","code":"SCA_REJECTED"}"""),
        )
        assertThat(BusinessApprovalStubs.requests("POST", "/api/v1/vop/verify")).isEmpty()
        assertThat(BusinessApprovalStubs.requests("POST", "/api/v1/$route")).isEmpty()
    }
}
