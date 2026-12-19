// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.FactoringService
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.hasItems
import org.hamcrest.CoreMatchers.notNullValue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import java.util.UUID
import kotlin.math.absoluteValue

@QuarkusTest
@QuarkusTestResource(FactoringPostgresResource::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(OrderAnnotation::class)
class FactoringFullE2eTest {
    @jakarta.inject.Inject
    lateinit var service: FactoringService

    @jakarta.inject.Inject
    lateinit var store: com.openbank.factoring.application.port.out.FactoringStore

    private val seed = UUID.randomUUID().toString()
    private val debtorIco = (UUID.randomUUID().mostSignificantBits % 100000000).absoluteValue
        .toString().padStart(8, '0')
    private lateinit var facilityId: String
    private lateinit var receivableId: String
    private lateinit var secondReceivableId: String
    private lateinit var receiptId: String

    @BeforeEach
    fun configureHttp() {
        RestAssured.basePath = "/api/v1/factoring"
    }

    @Test
    @Order(1)
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    fun `01 creates facility and global debtor limit through HTTP`() {
        facilityId = postJson(
            "/facilities",
            "e2e-facility-$seed",
            """{"sellerId":"seller-$seed","creditLimit":"100000.00","advanceRate":0.8,"feeRate":0.01}""",
        ).statusCode(200).body("creditLimit", equalTo("100000.00")).extract().path("id")
        postJson(
            "/debtor-limits",
            "e2e-limit-$seed",
            """{"debtorIco":"$debtorIco","creditLimit":"100000.00"}""",
        ).statusCode(200).body("debtorIco", equalTo(debtorIco))
    }

    @Test
    @Order(2)
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    fun `02 abstaining AI falls back to explicit human intake`() {
        postJson("/ai/intake-proposals", "", """{"documentReference":"invoice-$seed"}""")
            .statusCode(200).body("reason", containsString("No LLM is configured"))
        receivableId = postJson(
            "/receivables",
            "e2e-submit-$seed",
            """{"facilityId":"$facilityId","debtorIco":"$debtorIco","invoiceNumber":"INV-$seed","amount":"100000.00","dueDate":"2027-01-31"}""",
        ).statusCode(200).body("status", equalTo("SUBMITTED")).extract().path("id")
    }

    @Test
    @Order(3)
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    fun `03 maker verifies the receivable`() {
        postJson("/receivables/$receivableId/verification", "e2e-verify-$seed", "{}")
            .statusCode(200).body("status", equalTo("VERIFIED")).body("verifiedBy", equalTo("alice"))
    }

    @Test
    @Order(4)
    @TestSecurity(user = "bob", roles = ["ROLE_OPERATOR"])
    fun `04 independent checker approves and funding respects availability`() {
        postJson("/receivables/$receivableId/approval", "e2e-approve-$seed", "{}")
            .statusCode(200).body("status", equalTo("APPROVED")).body("approvedBy", equalTo("bob"))
        given().queryParam("debtorIco", debtorIco).queryParam("invoiceValue", "100000.00")
            .get("/facilities/$facilityId/availability").then().statusCode(200)
            .body("availableAdvance", equalTo("80000.00"))
        postJson("/receivables/$receivableId/funding", "e2e-fund-$seed", "{}")
            .statusCode(200).body("status", equalTo("FUNDING_PENDING")).body("fundedAmount", equalTo("80000.00"))
        postJson("/receivables/$receivableId/funding", "e2e-fund-$seed", "{}")
            .statusCode(200).body("id", equalTo(receivableId)).body("fundedAmount", equalTo("80000.00"))
        service.completeAccounting(receivableId, UUID.randomUUID().toString(), UUID.randomUUID().toString())
    }

    @Test
    @Order(5)
    @TestSecurity(user = "bob", roles = ["ROLE_OPERATOR"])
    fun `05 confirmed cash is allocated and receipt remains inspectable`() {
        receiptId = postJson(
            "/receipts",
            "e2e-receipt-$seed",
            """{"externalId":"bank-$seed","amount":"30000.00"}""",
        ).statusCode(200).body("unallocated", equalTo("30000.00")).extract().path("id")
        postJson(
            "/receipts/$receiptId/allocations",
            "e2e-allocation-$seed",
            """{"receivableId":"$receivableId"}""",
        ).statusCode(200).body("amount", equalTo("30000.00")).extract().path<String>("id")
            .let { service.completeAccounting(it, UUID.randomUUID().toString(), it) }
        given().get("/receipts/$receiptId").then().statusCode(200)
            .body("allocatedAmount", equalTo("30000.00")).body("unallocated", equalTo("0.00"))
    }

    @Test
    @Order(6)
    @TestSecurity(user = "bob", roles = ["ROLE_OPERATOR"])
    fun `06 credit note and recourse preserve the complete financial state`() {
        postJson(
            "/receivables/$receivableId/credit-notes",
            "e2e-credit-$seed",
            """{"amount":"10000.00"}""",
        ).statusCode(200).body("outstandingValue", equalTo("70000.00"))
        completePending(receivableId)
        postJson("/receivables/$receivableId/recourse", "e2e-recourse-$seed", "{}")
            .statusCode(200).body("status", equalTo("RECOURSE_PENDING"))
        completePending(receivableId)
        given().get("/receivables/$receivableId").then().statusCode(200)
            .body("originalValue", equalTo("100000.00"))
            .body("collectedAmount", equalTo("30000.00"))
            .body("creditedAmount", equalTo("10000.00"))
            .body("status", equalTo("RECOURSED"))
            .body("outstandingValue", equalTo("0.00"))
            .body("recourseAmount", equalTo("60000.00"))
            .body("verifiedBy", equalTo("alice"))
            .body("approvedBy", equalTo("bob"))
    }

    @Test
    @Order(7)
    @TestSecurity(user = "bob", roles = ["ROLE_OPERATOR"])
    fun `07 reports and immutable event evidence agree with the final state`() {
        given().queryParam(
            "asOf",
            "2027-03-02",
        ).queryParam("facilityId", facilityId).get("/reports/aging").then().statusCode(200)
            .body("size()", equalTo(0))
        given().get("/facilities/$facilityId/dilution").then().statusCode(200)
            .body("dilutionRate", equalTo("0.100000"))
        given().get("/receivables/$receivableId/events").then().statusCode(200)
            .body(
                "type",
                hasItems("RECEIVABLE_SUBMITTED", "RECEIVABLE_FUNDED", "CASH_ALLOCATED", "RECEIVABLE_RECOURSE"),
            )
            .body("find { it.type == 'RECEIVABLE_APPROVE' }.actor", equalTo("bob"))
            .body("id", notNullValue())
    }

    @Test
    @Order(8)
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    fun `08 second invoice enters the same facility and is verified by its maker`() {
        secondReceivableId = postJson(
            "/receivables",
            "e2e-submit-second-$seed",
            """{"facilityId":"$facilityId","debtorIco":"$debtorIco","invoiceNumber":"INV-SECOND-$seed","amount":"50000.00","dueDate":"2027-01-31"}""",
        ).statusCode(200).body("status", equalTo("SUBMITTED")).extract().path("id")
        postJson("/receivables/$secondReceivableId/verification", "e2e-verify-second-$seed", "{}")
            .statusCode(200).body("status", equalTo("VERIFIED")).body("verifiedBy", equalTo("alice"))
    }

    @Test
    @Order(9)
    @TestSecurity(user = "bob", roles = ["ROLE_OPERATOR"])
    fun `09 second invoice is approved funded and partially collected`() {
        postJson("/receivables/$secondReceivableId/approval", "e2e-approve-second-$seed", "{}")
            .statusCode(200).body("status", equalTo("APPROVED")).body("approvedBy", equalTo("bob"))
        given().queryParam("debtorIco", debtorIco).queryParam("invoiceValue", "50000.00")
            .get("/facilities/$facilityId/availability").then().statusCode(200)
            .body("availableAdvance", equalTo("40000.00"))
        postJson("/receivables/$secondReceivableId/funding", "e2e-fund-second-$seed", "{}")
            .statusCode(200).body("status", equalTo("FUNDING_PENDING")).body("fundedAmount", equalTo("40000.00"))
        service.completeAccounting(secondReceivableId, UUID.randomUUID().toString(), UUID.randomUUID().toString())
        val partialReceiptId = postJson(
            "/receipts",
            "e2e-partial-receipt-second-$seed",
            """{"externalId":"bank-partial-second-$seed","amount":"20000.00"}""",
        ).statusCode(200).extract().path<String>("id")
        postJson(
            "/receipts/$partialReceiptId/allocations",
            "e2e-partial-allocation-second-$seed",
            """{"receivableId":"$secondReceivableId"}""",
        ).statusCode(200).body("amount", equalTo("20000.00")).extract().path<String>("id")
            .let { service.completeAccounting(it, UUID.randomUUID().toString(), it) }
        given().get("/receivables/$secondReceivableId").then().statusCode(200)
            .body("status", equalTo("FUNDED"))
            .body("outstandingValue", equalTo("30000.00"))
            .body("collectedAmount", equalTo("20000.00"))
    }

    @Test
    @Order(10)
    @TestSecurity(user = "bob", roles = ["ROLE_OPERATOR"])
    fun `10 final cash settles second invoice and leaves unallocated cash`() {
        val finalReceiptId = postJson(
            "/receipts",
            "e2e-final-receipt-second-$seed",
            """{"externalId":"bank-final-second-$seed","amount":"40000.00"}""",
        ).statusCode(200).extract().path<String>("id")
        postJson(
            "/receipts/$finalReceiptId/allocations",
            "e2e-final-allocation-second-$seed",
            """{"receivableId":"$secondReceivableId"}""",
        ).statusCode(200).body("amount", equalTo("30000.00")).extract().path<String>("id")
            .let { service.completeAccounting(it, UUID.randomUUID().toString(), it) }
        given().get("/receipts/$finalReceiptId").then().statusCode(200)
            .body("allocatedAmount", equalTo("30000.00")).body("unallocated", equalTo("10000.00"))
        given().get("/receivables/$secondReceivableId").then().statusCode(200)
            .body("status", equalTo("SETTLED"))
            .body("fundedAmount", equalTo("40000.00"))
            .body("outstandingValue", equalTo("0.00"))
            .body("collectedAmount", equalTo("50000.00"))
            .body("recourseAmount", equalTo("0.00"))
        given().queryParam("debtorIco", debtorIco).queryParam("invoiceValue", "50000.00")
            .get("/facilities/$facilityId/availability").then().statusCode(200)
            .body("eligibleAdvance", equalTo("40000.00")).body("availableAdvance", equalTo("40000.00"))
        given().queryParam("asOf", "2027-03-02").queryParam("facilityId", facilityId)
            .get("/reports/aging").then().statusCode(200)
            .body("size()", equalTo(0))
        given().get("/facilities/$facilityId/dilution").then().statusCode(200)
            .body("dilutionRate", equalTo("0.066667"))
        given().get("/receivables/$secondReceivableId/events").then().statusCode(200)
            .body("type", hasItems("RECEIVABLE_SUBMITTED", "RECEIVABLE_FUNDED", "CASH_ALLOCATED"))
            .body("findAll { it.type == 'CASH_ALLOCATED' }.size()", equalTo(2))
        // 50 000 invoice, 40 000 advance, 500 fee: the seller is still owed 9 500.
        val release = store.pendingAccounting().single { it.receivableId == secondReceivableId }
        org.junit.jupiter.api.Assertions.assertEquals("RESERVE_RELEASE", release.kind.name)
        org.junit.jupiter.api.Assertions.assertEquals("9500.00", release.amount.amount.toPlainString())
        completePending(secondReceivableId)
        given().get("/receivables/$secondReceivableId/events").then().statusCode(200)
            .body("type", hasItems("RESERVE_RELEASED"))
    }

    private fun completePending(receivableId: String) {
        val operation = store.pendingAccounting().single { it.receivableId == receivableId }
        service.completeAccounting(operation.id, UUID.randomUUID().toString(), UUID.randomUUID().toString())
    }

    private fun postJson(path: String, key: String, body: String) = given().contentType(ContentType.JSON)
        .apply { if (key.isNotEmpty()) header("Idempotency-Key", key) }
        .body(body).post(path).then()
}
