// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.FactoringConflictException
import com.openbank.factoring.application.DebtorLimitReviewService
import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.approveFixtureLimit
import com.openbank.factoring.application.completeFixtureAccounting
import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import com.openbank.factoring.infrastructure.client.FactoringAccountingState
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.notNullValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.absoluteValue

@QuarkusTest
@QuarkusTestResource(FactoringPostgresResource::class)
@TestSecurity(user = "bob", roles = ["ROLE_OPERATOR"])
class FactoringApiTest {
    @Inject
    lateinit var service: FactoringService

    @Inject
    lateinit var reviews: DebtorLimitReviewService

    @Inject
    lateinit var accountingState: FactoringAccountingState

    @jakarta.inject.Inject
    lateinit var store: com.openbank.factoring.application.port.out.FactoringStore

    @Inject
    lateinit var em: jakarta.persistence.EntityManager

    @Inject
    lateinit var transaction: jakarta.transaction.UserTransaction

    private lateinit var invoice: Receivable

    @BeforeEach
    fun seed() {
        io.restassured.RestAssured.basePath = "/api/v1/factoring"
        val seed = UUID.randomUUID().toString()
        val ico = (UUID.randomUUID().mostSignificantBits % 100000000).absoluteValue.toString().padStart(8, '0')
        val facility = service.createFacility(
            "seller-$seed",
            Money.czk("100000"),
            BigDecimal("0.8"),
            BigDecimal("0.01"),
            "f-$seed",
            "alice",
        )
        reviews.approveFixtureLimit(ico, Money.czk("100000"), "l-$seed", "alice")
        invoice =
            service.submitReceivable(
                facility.id,
                ico,
                "INV-$seed",
                Money.czk("100000"),
                LocalDate.parse("2027-01-31"),
                "s-$seed",
                "alice",
            )
        service.verify(invoice.id, "alice", "v-$seed")
    }

    @Test
    fun `runs persisted verify approve fund cash credit and recourse flow`() {
        post("/approval", "approve-${invoice.id}").statusCode(200).body("status", equalTo("APPROVED"))
        post("/funding", "fund-${invoice.id}").statusCode(200).body("fundedAmount", equalTo("80000.00"))
        post("/funding", "fund-${invoice.id}").statusCode(200).body("id", equalTo(invoice.id))
        completeFunding(invoice.id)
        val receiptId = given().contentType(ContentType.JSON).header("Idempotency-Key", "receipt-${invoice.id}")
            .body("""{"externalId":"bank-${invoice.id}","amount":"30000.00"}""").post("/receipts")
            .then().statusCode(200).body("unallocated", equalTo("30000.00")).extract().path<String>("id")
        given().contentType(ContentType.JSON).header("Idempotency-Key", "stale-allocation-${invoice.id}")
            .body("""{"receivableId":"${invoice.id}","expectedAmount":"40000.00"}""")
            .post("/receipts/$receiptId/allocations")
            .then().statusCode(409)
        assertEquals(Money.ZERO, service.receipt(receiptId).allocatedAmount)
        given().contentType(ContentType.JSON).header("Idempotency-Key", "allocate-${invoice.id}")
            .body("""{"receivableId":"${invoice.id}","expectedAmount":"30000.00"}""")
            .post("/receipts/$receiptId/allocations")
            .then().statusCode(200).body("amount", equalTo("30000.00")).extract().path<String>("id")
            .let { service.completeFixtureAccounting(it) }
        post(
            "/credit-notes",
            "credit-${invoice.id}",
            """{"amount":"10000.00"}""",
        ).statusCode(200).body("outstandingValue", equalTo("70000.00"))
        post("/recourse", "early-${invoice.id}").statusCode(409)
        completePending(invoice.id)
        post("/recourse", "recourse-${invoice.id}").statusCode(200).body("status", equalTo("RECOURSE_PENDING"))
        completePending(invoice.id)
        given().get("/receivables/${invoice.id}").then().statusCode(200)
            .body("status", equalTo("RECOURSED"))
            .body("collectedAmount", equalTo("30000.00"))
            .body("recourseAmount", equalTo("60000.00"))
            .body("outstandingValue", equalTo("0.00"))
    }

    @Test
    fun `legacy allocation request remains compatible and replays its original allocation`() {
        post("/approval", "approve-${invoice.id}").statusCode(200)
        post("/funding", "fund-${invoice.id}").statusCode(200)
        completeFunding(invoice.id)
        val receiptId = given().contentType(ContentType.JSON).header("Idempotency-Key", "receipt-${invoice.id}")
            .body("""{"externalId":"bank-${invoice.id}","amount":"30000.00"}""").post("/receipts")
            .then().statusCode(200).extract().path<String>("id")
        fun allocate() = given().contentType(ContentType.JSON).header("Idempotency-Key", "allocate-${invoice.id}")
            .body("""{"receivableId":"${invoice.id}"}""").post("/receipts/$receiptId/allocations")
            .then().statusCode(200).body("amount", equalTo("30000.00")).extract().path<String>("id")
        val id = allocate()
        assertEquals(id, allocate())
        service.completeFixtureAccounting(id)
        assertEquals(Money.czk("30000"), service.receipt(receiptId).allocatedAmount)
    }

    @Test
    fun `operator retries only a failed accounting operation over HTTP`() {
        post("/approval", "approve-${invoice.id}").statusCode(200)
        post("/funding", "fund-${invoice.id}").statusCode(200)
        val original = service.accounting(invoice.id)!!
        accountingState.failed(invoice.id, "closed day")

        given().contentType(ContentType.JSON).header("Idempotency-Key", "retry-${invoice.id}")
            .body("{}").post("/accounting-operations/${invoice.id}/retry").then()
            .statusCode(200).body("status", equalTo("PENDING"))
            .body("idempotencyKey", equalTo(original.idempotencyKey))
            .body("transactionId", equalTo(original.transactionId))
        given().contentType(ContentType.JSON).header("Idempotency-Key", "retry-again-${invoice.id}")
            .body("{}").post("/accounting-operations/${invoice.id}/retry").then().statusCode(409)
        given().get("/receivables/${invoice.id}/events").then()
            .body("find { it.type == 'ACCOUNTING_RETRY_REQUESTED' }.actor", equalTo("bob"))
    }

    @Test
    fun `missing idempotency key and unknown receivable have stable status codes`() {
        given().contentType(
            ContentType.JSON,
        ).body("{}").post("/receivables/${UUID.randomUUID()}/funding").then().statusCode(400)
        postOnUnknown().statusCode(404)
        given().contentType(ContentType.JSON).body("{}").post("/ai/intake-proposals").then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "nobody", roles = [])
    fun `rejects a caller without an allowed role`() {
        given().auth().none().get("/receivables/${invoice.id}").then().statusCode(403)
    }

    @Test
    fun `concurrent funding has exactly one winner`() {
        service.approve(invoice.id, "different-checker", "concurrent-approve-${invoice.id}")
        val executor = Executors.newFixedThreadPool(2)
        try {
            val responses = (1..2).map { attempt ->
                executor.submit<Int> {
                    post("/funding", "concurrent-fund-${invoice.id}-$attempt").extract().statusCode()
                }
            }.map { it.get(30, TimeUnit.SECONDS) }
            org.junit.jupiter.api.Assertions.assertEquals(listOf(200, 409), responses.sorted())
            assertEquals(Money.czk("80000"), service.receivable(invoice.id).fundedAmount)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `the same invoice written differently is refused and the event names the signed-in user`() {
        val duplicate = """{"facilityId":"${invoice.facilityId}","debtorIco":"${invoice.debtorIco}",""" +
            """"invoiceNumber":"${invoice.invoiceNumber.lowercase().replace('-', ' ')}",""" +
            """"amount":"100000.00","dueDate":"2027-01-31"}"""
        given().contentType(ContentType.JSON).header("Idempotency-Key", "duplicate-${invoice.id}")
            .body(duplicate).post("/receivables").then().statusCode(409)
        val id = given().contentType(ContentType.JSON).header("Idempotency-Key", "second-${invoice.id}")
            .body(duplicate.replace("inv ", "other ")).post("/receivables")
            .then().statusCode(200).extract().path<String>("id")
        given().get("/receivables/$id/events").then()
            .body("find { it.type == 'RECEIVABLE_SUBMITTED' }.actor", equalTo("bob"))
    }

    @Test
    fun `late ledger proof stays failed in the database until an explicit retry`() {
        service.approve(invoice.id, "bob", "late-proof-approve-${invoice.id}")
        service.fund(invoice.id, "bob", "late-proof-fund-${invoice.id}")
        // Read each committed transition in its own transaction. The test request-scoped
        // EntityManager would otherwise cache the initial PENDING row across writes.
        val operation = accountingState.operation(invoice.id)
        val journalId = UUID.randomUUID().toString()
        service.failAccounting(operation.id, "operator reconciliation")
        assertEquals(AccountingStatus.FAILED, accountingState.operation(operation.id).status)

        service.journalPosted(operation.id, journalId, operation.transactionId)
        val stopped = accountingState.operation(operation.id)
        assertEquals(AccountingStatus.FAILED, stopped.status)
        assertEquals(journalId, stopped.journalId)
        assertEquals("operator reconciliation", stopped.failure)
        assertThrows(FactoringConflictException::class.java) {
            service.completeAccounting(operation.id, journalId, operation.transactionId)
        }
        assertEquals(stopped, accountingState.operation(operation.id))
        assertEquals(ReceivableStatus.FUNDING_PENDING, requireNotNull(accountingState.receivable(invoice.id)).status)

        service.retryAccounting(operation.id, "operator", "late-proof-retry-${invoice.id}")
        service.completeAccounting(operation.id, journalId, operation.transactionId)
        val completed = accountingState.operation(operation.id)
        assertEquals(AccountingStatus.RECORDED, completed.status)
        assertEquals(journalId, completed.journalId)
        assertEquals(operation.transactionId, completed.recordOnlyId)
        assertEquals(ReceivableStatus.FUNDED, requireNotNull(accountingState.receivable(invoice.id)).status)
    }

    @Test
    fun `two attempts that both waited for the lock apply a credit note once`() {
        service.approve(invoice.id, "bob", "race-approve-${invoice.id}")
        service.fund(invoice.id, "bob", "race-fund-${invoice.id}")
        completeFunding(invoice.id)
        service.creditNote(invoice.id, Money.czk("5000"), "bob", "race-credit-${invoice.id}")
        val credit = store.pendingAccounting().single { it.receivableId == invoice.id }
        val journalId = UUID.randomUUID().toString()
        service.journalPosted(credit.id, journalId, credit.transactionId)
        val executor = Executors.newFixedThreadPool(2)
        try {
            transaction.begin()
            store.lockReceivable(invoice.id)
            val attempts = (1..2).map {
                executor.submit { service.completeAccounting(credit.id, journalId, null) }
            }
            waitForBlockedAttempts(2)
            transaction.commit()
            attempts.forEach { it.get(30, TimeUnit.SECONDS) }
            assertEquals(Money.czk("5000"), service.receivable(invoice.id).creditedAmount)
        } finally {
            executor.shutdownNow()
        }
    }

    /** Both attempts must already have read the unfinished operation, or the race is not tested. */
    private fun waitForBlockedAttempts(expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        val waiting = "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() " +
            "AND wait_event_type = 'Lock'"
        while ((em.createNativeQuery(waiting).singleResult as Number).toInt() < expected) {
            check(System.nanoTime() < deadline) { "The attempts never reached the lock" }
            // pg_stat_activity is frozen per transaction.
            em.createNativeQuery("SELECT 1 FROM pg_stat_clear_snapshot()").resultList
            Thread.sleep(100)
        }
    }

    @Test
    fun `AI is offline and returns explicit abstention`() {
        given().contentType(ContentType.JSON).body("""{"documentReference":"document-1"}""")
            .post("/ai/intake-proposals").then().statusCode(200).body("reason", notNullValue())
    }

    private fun completePending(receivableId: String) {
        val operation = store.pendingAccounting().single { it.receivableId == receivableId }
        service.completeFixtureAccounting(operation.id, hasCustomerSide = operation.kind != AccountingKind.CREDIT_NOTE)
    }

    private fun completeFunding(id: String) = service.completeFixtureAccounting(id)

    private fun post(action: String, key: String, body: String = "{}") = given().contentType(
        ContentType.JSON,
    ).header("Idempotency-Key", key).body(body).post("/receivables/${invoice.id}$action").then()
    private fun postOnUnknown() = given().contentType(
        ContentType.JSON,
    ).header(
        "Idempotency-Key",
        "unknown-${UUID.randomUUID()}",
    ).body("{}").post("/receivables/${UUID.randomUUID()}/funding").then()
}
