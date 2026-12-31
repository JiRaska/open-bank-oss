// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.domestic.contract.Psd2PaymentPactFixture
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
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
@QuarkusTestResource(DomesticPaymentOutboxAtomicityIT.NoDispatchInMemoryKafkaResource::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_domestic_payment_it")],
)
class DomesticThirdPartyReadIT {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var approvalStore: ApprovalStore

    @Test
    @TestSecurity(user = PSD2, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-psd2"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `psd2-service reads its own payment in the customer view and no other`() {
        read(stored(ownKey(), "HELD")).statusCode(200).body("status", equalTo("RECEIVED"))
        read(stored(ownKey(), "REJECTED", "'SANCTIONS_HIT'", "'list entry 42'")).statusCode(200)
            .body("rejectReason", equalTo("DECLINED"))
            .body("rejectDetail", nullValue())
        read(stored("customer-${UUID.randomUUID()}", "SETTLED")).statusCode(404)
            .body("status", not(equalTo("SETTLED")))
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

        val legacy = UUID.randomUUID()
        val legacyPayment = stored("psd2-payment:$legacy", "SETTLED", verified = false)
        read(legacyPayment).statusCode(404)
        find(legacy).statusCode(200).body("outcome", equalTo("UNKNOWN")).body("paymentId", nullValue())

        val made = stored("psd2-payment:$initiation", "RECEIVED")
        find(initiation).statusCode(200).body("outcome", equalTo("FOUND")).body("paymentId", equalTo("$made"))
    }

    @Test
    @TestSecurity(user = "service-account-openbank-billing", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-billing"),
            Claim(key = "preferred_username", value = "service-account-openbank-billing"),
        ],
    )
    fun `another service account reads no payment`() {
        read(stored(ownKey(), "SETTLED")).statusCode(403)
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
    fun `the psd2 name on another client's token reads no payment`() {
        read(stored(ownKey(), "SETTLED")).statusCode(403)
    }

    @Test
    @TestSecurity(user = PSD2, roles = ["ROLE_API", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-psd2"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `psd2-service cannot use staff or customer operations even with an operator role`() {
        val payment = stored("customer-${UUID.randomUUID()}", "SETTLED")
        val pending = stored("customer-${UUID.randomUUID()}", "RECEIVED")
        RestAssured.given().get("/api/v1/domestic-payments").then().statusCode(403)
        RestAssured.given().get("/api/v1/domestic-payments/$payment/confirmation").then().statusCode(403)
        RestAssured.given().contentType("application/json").body(mapOf("targetStatus" to "CANCELLED"))
            .patch("/api/v1/domestic-payments/$pending/status").then().statusCode(403)
        RestAssured.given().contentType("application/json")
            .header("Idempotency-Key", "test-${UUID.randomUUID()}")
            .header("X-OpenBank-Original-Submission-Key-Digest", "a".repeat(64))
            .body(
                mapOf(
                    "debtorAccountId" to UUID.randomUUID().toString(),
                    "debtorAccountNumber" to "1234567899",
                    "debtorBankCode" to "0800",
                    "debtorName" to "Example",
                    "creditorAccountNumber" to "9876543211",
                    "creditorBankCode" to "0100",
                    "creditorName" to "Example",
                    "amount" to 100,
                    "currency" to "CZK",
                    "priority" to "STANDARD",
                ),
            ).post("/api/v1/domestic-payments/approval-releases").then().statusCode(403)
        RestAssured.given().contentType("application/json")
            .header("Idempotency-Key", "test-${UUID.randomUUID()}")
            .body(mapOf("debtorAccountId" to UUID.randomUUID().toString(), "customerSubmissionScope" to "a".repeat(64)))
            .post("/api/v1/domestic-payments/submissions/lookup").then().statusCode(403)
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT status FROM domestic_payments WHERE payment_id = ?").use { statement ->
                statement.setObject(1, pending)
                statement.executeQuery().use { result ->
                    check(result.next() && result.getString(1) == "RECEIVED")
                }
            }
        }
    }

    @Test
    @TestSecurity(user = PSD2, roles = ["ROLE_API", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUBJECT),
            Claim(key = "azp", value = "openbank-psd2"),
            Claim(key = "preferred_username", value = PSD2),
        ],
    )
    fun `psd2-service cannot see or decide approvals with an operator role`() {
        val approval = runOnSafeVertxContext {
            approvalStore.create("domestic-payment.transitionStatus", UUID.randomUUID().toString(), "test-maker")
        }
        RestAssured.given().get("/api/v1/domestic-payments/approvals").then().statusCode(403)
        RestAssured.given().contentType("application/json").body(mapOf("approve" to true))
            .patch("/api/v1/domestic-payments/approvals/${approval.id}").then().statusCode(403)
        val unchanged = runOnSafeVertxContext { approvalStore.find(approval.id) }
        check(unchanged?.status == ApprovalStatus.PENDING && unchanged.decidedBy == null)
    }

    @Test
    @TestSecurity(user = "pact-verifier", roles = ["ROLE_API", "ROLE_OPERATOR"])
    fun `the pact state creates its payment as psd2-service, whoever the test runs as`() {
        Psd2PaymentPactFixture.seedPayment(dataSource)
        read(Psd2PaymentPactFixture.paymentId).statusCode(200)
    }

    private fun ownKey() = "psd2-payment:${UUID.randomUUID()}"

    private fun read(paymentId: UUID): ValidatableResponse =
        RestAssured.given().get("/api/v1/domestic-payments/$paymentId").then()

    private fun find(initiation: UUID): ValidatableResponse =
        RestAssured.given().get("/api/v1/domestic-payments/third-party/$initiation").then()

    private fun stored(
        key: String,
        status: String,
        reason: String = "NULL",
        detail: String = "NULL",
        verified: Boolean = true,
    ): UUID {
        val id = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.createStatement().executeUpdate(
                """
                INSERT INTO domestic_payments (id, payment_id, idempotency_key, status, debtor_account_id,
                    debtor_account_number, debtor_bank_code, debtor_name, creditor_account_number,
                    creditor_bank_code, creditor_name, amount, currency, priority, transfer_scope,
                    end_to_end_id, reject_reason, reject_detail, initiated_by_psd2)
                VALUES (nextval('domestic_payments_seq'), '$id', '$key', '$status', '${UUID.randomUUID()}', '1234567899', '0800', 'Alice Example',
                    '9876543211', '0100', 'Brno Utility', 100.00, 'CZK', 'STANDARD', 'EXTERNAL',
                    'E2E-$id', $reason, $detail, $verified)
                """.trimIndent(),
            )
        }
        return id
    }

    private companion object {
        const val PSD2 = "service-account-openbank-psd2"
        const val SUBJECT = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a92"
    }
}
