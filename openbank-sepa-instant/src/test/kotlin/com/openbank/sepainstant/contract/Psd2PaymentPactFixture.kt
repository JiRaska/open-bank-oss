// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.contract

import io.quarkus.arc.Arc
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.quarkus.test.security.TestIdentityAssociation
import io.restassured.RestAssured.given
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID
import javax.sql.DataSource

/**
 * States and caller for psd2-service's `PaymentPactConsumerTest` (#15016). Only its own principal may use
 * `psd2-payment:` keys or read such a payment, so the replay has to be that principal.
 */
object Psd2PaymentPactFixture {
    const val CREATE_STATE = "psd2-service may initiate an instant payment"
    const val READ_STATE = "an instant payment initiated by psd2-service exists"
    val STATES = setOf(CREATE_STATE, READ_STATE)

    /** Must equal PAYMENT in the consumer test. */
    val paymentId: UUID = UUID.fromString("c5016001-0000-4000-8000-000000000002")
    private const val KEY = "psd2-payment:c5016001-0000-4000-8000-000000000003"

    val identity: QuarkusSecurityIdentity =
        QuarkusSecurityIdentity.builder().setPrincipal(Psd2Token).addRole("ROLE_API").build()

    /**
     * Created over HTTP as psd2-service, then given the id the pact asks for. Runs twice per interaction, and
     * before the test body, so it takes the identity itself; `@TestSecurity` sets it anew for the next test.
     */
    fun seedPayment(dataSource: DataSource) {
        Arc.container().instance(TestIdentityAssociation::class.java).get().setTestIdentity(identity)
        dataSource.connection.use { connection ->
            val exists = connection.prepareStatement("SELECT 1 FROM sct_inst_payments WHERE payment_id = ?").use {
                it.setObject(1, paymentId)
                it.executeQuery().next()
            }
            if (exists) return
            given().contentType("application/json").header("Idempotency-Key", KEY).body(ORDER)
                .post("/api/v1/sepa-instant").then().statusCode(201)
            connection.prepareStatement("UPDATE sct_inst_payments SET payment_id = ? WHERE idempotency_key = ?").use {
                it.setObject(1, paymentId)
                it.setString(2, KEY)
                check(it.executeUpdate() == 1) { "the seeded payment was not stored" }
            }
        }
    }

    private const val ORDER = """{"idempotencyKey":"psd2-payment:c5016001-0000-4000-8000-000000000003",
        "debtorAccountId":"c5016002-0000-4000-8000-000000000001",
        "debtorIban":"CZ6508000000192000145399","debtorName":"Synthetic Payer",
        "creditorIban":"DE89370400440532013000","creditorName":"Synthetic Payee",
        "amount":250.00,"currency":"EUR","endToEndId":"c5016001000040008000000000000003"}"""

    private object Psd2Token : JsonWebToken {
        private val claims = mapOf(
            "azp" to "openbank-psd2",
            "preferred_username" to "service-account-openbank-psd2",
            "sub" to "00000000-0000-4000-8000-000000015016",
        )

        override fun getName(): String = "service-account-openbank-psd2"
        override fun getClaimNames(): Set<String> = claims.keys

        @Suppress("UNCHECKED_CAST") // the interface's own unchecked signature
        override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
    }
}
