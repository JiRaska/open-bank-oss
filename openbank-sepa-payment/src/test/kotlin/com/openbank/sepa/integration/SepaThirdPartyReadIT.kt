// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.integration

import com.openbank.sepa.contract.Psd2PaymentPactFixture
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.response.ValidatableResponse
import jakarta.inject.Inject
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.not
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/** The read boundary of third-party payments (#15016) over real HTTP, roles and rows. */
@QuarkusTest
@QuarkusTestResource(SepaPaymentOutboxAtomicityIT.NoDispatchInMemoryKafkaResource::class)
@QuarkusTestResource(com.openbank.sepa.it.PostgresRedisTestResource::class)
class SepaThirdPartyReadIT {
    @Inject
    lateinit var dataSource: DataSource

    @Test
    @TestSecurity(user = PSD2, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-psd2"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `psd2-service reads its own payment and no other`() {
        read(stored(ownKey(), "RECEIVED")).statusCode(200).body("status", equalTo("RECEIVED"))
        read(stored(ownKey(), "REJECTED", "'SANCTIONS_HIT'", "'list entry 42'")).statusCode(200)
            .body("status", equalTo("REJECTED"))
            .body("rejectReason", nullValue())
            .body("rejectDetail", nullValue())
        read(stored("customer-${UUID.randomUUID()}", "RECEIVED")).statusCode(404)
            .body("status", not(equalTo("RECEIVED")))
    }

    @Test
    @TestSecurity(user = PSD2, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-psd2"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `psd2-service finds a payment by its initiation, and is told when there is none`() {
        val initiation = UUID.randomUUID()
        find(initiation).statusCode(200).body("outcome", equalTo("UNKNOWN")).body("paymentId", nullValue())

        val made = stored("psd2-payment:$initiation", "RECEIVED")
        find(initiation).statusCode(200).body("outcome", equalTo("FOUND")).body("paymentId", equalTo("$made"))
    }

    @Test
    @TestSecurity(user = BILLING, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = BILLING),
        ],
    )
    fun `another service account finds no payment`() {
        read(stored(ownKey(), "RECEIVED")).statusCode(403)
        find(UUID.randomUUID()).statusCode(403)
    }

    @Test
    @TestSecurity(user = PSD2, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `the psd2 name on another client's token finds no payment`() {
        read(stored(ownKey(), "RECEIVED")).statusCode(403)
        find(UUID.randomUUID()).statusCode(403)
    }

    @Test
    @TestSecurity(user = "pact-verifier", roles = ["ROLE_API", "ROLE_OPERATOR"])
    fun `the pact state creates its payment as psd2-service, whoever the test runs as`() {
        Psd2PaymentPactFixture.seedPayment(dataSource)
        read(Psd2PaymentPactFixture.paymentId).statusCode(200)
    }

    private fun ownKey() = "psd2-payment:${UUID.randomUUID()}"

    private fun read(paymentId: UUID): ValidatableResponse =
        RestAssured.given().get("/api/v1/sepa-payments/$paymentId").then()

    private fun find(initiation: UUID): ValidatableResponse =
        RestAssured.given().get("/api/v1/sepa-payments/third-party/$initiation").then()

    private fun stored(key: String, status: String, reason: String = "NULL", detail: String = "NULL"): UUID {
        val id = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.createStatement().executeUpdate(
                """
                INSERT INTO sepa_payments (id, payment_id, idempotency_key, payment_type, status, debtor_account_id,
                    debtor_iban, debtor_name, creditor_iban, creditor_name, amount, currency,
                    end_to_end_id, reject_reason, reject_detail)
                VALUES (nextval('sepa_payments_seq'), '$id', '$key', 'SCT', '$status', '${UUID.randomUUID()}',
                    'CZ6508000000192000145399', 'Alice Example', 'DE89370400440532013000', 'Berlin Utility',
                    10.00, 'EUR', 'E2E-synthetic', $reason, $detail)
                """.trimIndent(),
            )
        }
        return id
    }

    private companion object {
        const val PSD2 = "service-account-openbank-psd2"
        const val BILLING = "service-account-openbank-billing"
        const val SUBJECT = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a92"
    }
}
