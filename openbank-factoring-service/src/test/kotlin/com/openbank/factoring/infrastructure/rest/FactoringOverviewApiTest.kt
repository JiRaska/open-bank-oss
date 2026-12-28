// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.DebtorLimitReviewService
import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.approveFixtureLimit
import com.openbank.factoring.application.completeFixtureAccounting
import com.openbank.factoring.application.port.out.VerifiedCompany
import com.openbank.factoring.application.port.out.VerifiedCompanyDirectory
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.infrastructure.client.FactoringAccountingState
import io.quarkus.test.InjectMock
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured
import io.restassured.RestAssured.given
import io.restassured.path.json.JsonPath
import jakarta.inject.Inject
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.hasItem
import org.hamcrest.CoreMatchers.hasItems
import org.hamcrest.CoreMatchers.notNullValue
import org.hamcrest.CoreMatchers.nullValue
import org.hamcrest.Matchers.hasKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource
import kotlin.math.absoluteValue

/** The database is shared with the other tests, so totals are compared as a difference. */
@QuarkusTest
@QuarkusTestResource(FactoringPostgresResource::class)
@TestSecurity(user = "viewer", roles = ["ROLE_VIEWER"])
class FactoringOverviewApiTest {
    @Inject
    lateinit var service: FactoringService

    @Inject
    lateinit var reviews: DebtorLimitReviewService

    @Inject
    lateinit var accountingState: FactoringAccountingState

    @Inject
    lateinit var dataSource: DataSource

    private lateinit var facility: Facility

    @InjectMock
    lateinit var companies: VerifiedCompanyDirectory

    private lateinit var seed: String
    private lateinit var ico: String

    @BeforeEach
    fun seed() {
        RestAssured.basePath = "/api/v1/factoring"
        seed = UUID.randomUUID().toString()
        ico = (UUID.randomUUID().mostSignificantBits % 100000000).absoluteValue.toString().padStart(8, '0')
        facility = service.createFacility(
            "seller-$seed",
            Money.czk("500000"),
            BigDecimal("0.8"),
            BigDecimal("0.01"),
            "f-$seed",
            "alice",
        )
        reviews.approveFixtureLimit(ico, Money.czk("400000"), "l-$seed", "alice")
    }

    @Test
    fun `overview counts each state, overdue invoices, failed accounting and unallocated cash`() {
        val before = overview()
        submit("A")
        funded("B", LocalDate.parse("2020-01-31"))
        val failed = fundingRequested("C")
        accountingState.failed(failed.id, "closed day")
        service.receiveCash("bank-$seed", Money.czk("250"), "alice", "r-$seed")

        val after = overview()

        assertEquals(1, count(after, "SUBMITTED") - count(before, "SUBMITTED"))
        assertEquals(1, count(after, "FUNDED") - count(before, "FUNDED"))
        assertEquals(1, count(after, "FUNDING_PENDING") - count(before, "FUNDING_PENDING"))
        assertEquals(1, after.getInt("accountingFailed") - before.getInt("accountingFailed"))
        assertEquals(1, after.getInt("overdue.count") - before.getInt("overdue.count"))
        assertEquals(BigDecimal("1000.00"), amount(after, "overdue") - amount(before, "overdue"))
        assertEquals(BigDecimal("250.00"), amount(after, "unallocatedCash") - amount(before, "unallocatedCash"))
    }

    @Test
    fun `lists filter by state, failure, overdue and text, and say when more rows exist`() {
        val submitted = submit("A")
        val overdue = funded("B", LocalDate.parse("2020-01-31"))
        val failed = fundingRequested("C")
        accountingState.failed(failed.id, "closed day")

        assertEquals(listOf(submitted.id), ids("status=SUBMITTED&search=$seed"))
        assertEquals(listOf(overdue.id), ids("overdue=true&search=$seed"))
        assertEquals(listOf(failed.id), ids("accountingFailed=true&search=$seed"))
        assertEquals(listOf(overdue.id, submitted.id, failed.id).toSet(), ids("search=$ico").toSet())
        assertTrue(ids("search=$seed%25").isEmpty(), "a percent sign is text, not a wildcard")
        given().get("/receivables?search=$seed&status=FUNDING_PENDING").then().statusCode(200)
            .body("items[0].accounting.status", equalTo("FAILED"))
            .body("items[0].accounting.failure", equalTo("closed day"))
        given().get("/receivables?search=$seed&status=FUNDED").then().statusCode(200)
            .body("items[0]", hasKey("accounting"))
            .body("items[0].accounting", nullValue())

        val first = given().get("/receivables?search=$seed&limit=2").then().statusCode(200)
            .body("hasMore", equalTo(true)).extract().jsonPath().getList<String>("items.receivable.id")
        val second = given().get("/receivables?search=$seed&limit=2&offset=2").then().statusCode(200)
            .body("hasMore", equalTo(false)).extract().jsonPath().getList<String>("items.receivable.id")
        assertEquals(3, (first + second).toSet().size)
    }

    @Test
    fun `search finds Czech names and payment numbers whatever their case`() {
        facility = service.createFacility(
            "Řeznictví Žáček $seed",
            Money.czk("500000"),
            BigDecimal("0.8"),
            BigDecimal("0.01"),
            "cz-$seed",
            "alice",
        )
        val invoice = submit("A")
        val receipt = service.receiveCash("Úhrada $seed", Money.czk("10"), "alice", "cz-r-$seed")

        listOf("řeznictví žáček $seed", "ŘEZNICTVÍ ŽÁČEK $seed").forEach { text ->
            given().queryParam("search", text).get("/receivables").then().statusCode(200)
                .body("items.receivable.id", equalTo(listOf(invoice.id)))
        }
        given().queryParam("search", "úHRADA $seed").get("/receipts").then().statusCode(200)
            .body("items.id", equalTo(listOf(receipt.id)))
            .body("items[0].receivedAt", notNullValue())
        given().queryParam("search", "x".repeat(65)).get("/receipts").then().statusCode(400)
    }

    @Test
    fun `accounting operations of an invoice are listed, an unknown invoice is 404`() {
        val invoice = funded("A", LocalDate.parse("2027-01-31"))
        given().get("/receivables/${invoice.id}/accounting-operations").then().statusCode(200)
            .body("size()", equalTo(1))
            .body("[0].kind", equalTo("FUNDING"))
            .body("[0].status", equalTo("RECORDED"))
        given().get("/receivables/${UUID.randomUUID()}/accounting-operations").then().statusCode(404)
    }

    @Test
    fun `limits show the same exposure that funding checks`() {
        funded("A", LocalDate.parse("2027-01-31"))
        submit("B")
        assertEquals("800.00", row("/facilities", "sellerId", facility.sellerId)["used"])
        val debtor = row("/debtor-limits", "debtorIco", ico)
        assertEquals("800.00", debtor["used"])
        assertEquals("400000.00", debtor["creditLimit"])
    }

    @Test
    fun `an allocation waiting for its journal is no longer available cash`() {
        val invoice = funded("A", LocalDate.parse("2027-01-31"))
        val receipt = service.receiveCash("bank-$seed", Money.czk("1500"), "alice", "r-$seed")
        service.allocateReceipt(receipt.id, invoice.id, "alice", "a-$seed")

        val shown = row("/receipts", "id", receipt.id)
        assertEquals("1000.00", shown["reservedAmount"])
        assertEquals("500.00", shown["availableAmount"])
        given().get("/receipts?unallocatedOnly=true&limit=100").then().body("items.id", hasItem(receipt.id))
    }

    @Test
    fun `a verified company spans only its exact facility and debtor relationships`() {
        val party = UUID.randomUUID()
        val attested = VerifiedCompany(party, UUID.randomUUID(), ico, Instant.now(), 1)
        Mockito.`when`(companies.resolve(party)).thenReturn(attested)
        val funded = funded("360", LocalDate.parse("2027-01-31"))
        val second = submitUnderUnverifiedFacility(party)
        // Even a seller label equal to the party UUID provides no attestation.
        val before = given().get("/companies/$party").then().statusCode(200).extract().jsonPath()
        assertEquals(party.toString(), before.getString("partyId"))
        // KYB alone proves the buyer. A facility needs separate, still-live bank evidence.
        assertEquals(ico, before.getString("debtor.debtorIco"))
        assertTrue(before.getMap<String, Any?>("$").let { it.containsKey("facility") && it["facility"] == null })
        attestFacility(attested)
        given().get("/companies/$party").then().statusCode(200)
            .body("partyId", equalTo(party.toString()))
            .body("facility.id", equalTo(facility.id))
            .body("facility.used", equalTo("800.00"))
            .body("debtor.debtorIco", equalTo(ico))
            .body("debtor.used", equalTo("800.00"))
        Mockito.`when`(companies.resolve(party)).thenReturn(attested.copy(verifiedAt = Instant.now().plusSeconds(3600)))
        val future = given().get("/companies/$party").then().statusCode(200).extract().jsonPath()
        assertTrue(future.getString("facility") == null && future.getString("debtor") == null)
        Mockito.`when`(companies.resolve(party)).thenReturn(attested.copy(version = attested.version + 1))
        val revised = given().get("/companies/$party").then().statusCode(200).extract().jsonPath()
        assertTrue(revised.getString("facility") == null)
        assertEquals(ico, revised.getString("debtor.debtorIco"))
        Mockito.`when`(companies.resolve(party)).thenReturn(attested)
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE factoring_party_links SET verified_at = CURRENT_TIMESTAMP - INTERVAL '2 hours', " +
                    "valid_until = CURRENT_TIMESTAMP - INTERVAL '1 hour' WHERE party_id = ?",
            ).use { statement ->
                statement.setObject(1, party)
                assertEquals(1, statement.executeUpdate())
            }
        }
        val expired = given().get("/companies/$party").then().statusCode(200).extract().jsonPath()
        assertTrue(expired.getString("facility") == null)
        assertEquals(ico, expired.getString("debtor.debtorIco"))
        Mockito.`when`(companies.resolve(party)).thenReturn(attested.copy(evidenceId = UUID.randomUUID()))
        val changed = given().get("/companies/$party").then().statusCode(200).extract().jsonPath()
        assertTrue(changed.getMap<String, Any?>("$").let { it["facility"] == null && it["debtor"] == null })
        Mockito.`when`(companies.resolve(party)).thenReturn(null)
        val revoked = given().get("/companies/$party").then().statusCode(200).extract().jsonPath()
        assertTrue(revoked.getMap<String, Any?>("$").values.count { it != null } == 1)
        given().queryParam("facilityId", facility.id).get("/receivables").then().statusCode(200)
            .body("items.receivable.id", equalTo(listOf(funded.id)))
        given().queryParam("debtorIco", ico).get("/receivables").then().statusCode(200)
            .body("items.receivable.id", hasItems(funded.id, second.id))
        given().queryParam(
            "debtorIco",
            ico,
        ).queryParam("facilityId", facility.id).get("/receivables").then().statusCode(400)
    }

    @Test
    @TestSecurity(user = "risk", roles = ["ROLE_CREDIT_RISK"])
    fun `credit risk cannot read the party projection using invoice authority alone`() {
        given().get("/companies/$seed").then().statusCode(403)
        Mockito.verifyNoInteractions(companies)
    }

    @Test
    fun `invalid filters are refused as bad input`() {
        listOf(
            "status=NOPE",
            "facilityId=invalid",
            "debtorIco=123",
            "limit=0",
            "limit=101",
            "offset=-1",
            "search=${"x".repeat(65)}",
        ).forEach {
            given().get("/receivables?$it").then().statusCode(400)
        }
    }

    @Test
    @TestSecurity(user = "nobody", roles = [])
    fun `a caller without a staff role sees nothing`() {
        listOf("/overview", "/receivables", "/facilities", "/debtor-limits", "/receipts").forEach {
            given().get(it).then().statusCode(403)
        }
    }

    private fun submitUnderUnverifiedFacility(party: UUID): Receivable {
        val other = service.createFacility(
            party.toString(),
            Money.czk("500000"),
            BigDecimal("0.8"),
            BigDecimal("0.01"),
            "other-$seed",
            "alice",
        )
        return service.submitReceivable(
            other.id,
            ico,
            "second-$seed",
            Money.czk("250"),
            LocalDate.parse("2027-01-31"),
            "other-invoice-$seed",
            "alice",
        )
    }

    private fun attestFacility(attested: VerifiedCompany) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO factoring_party_links (party_id, facility_id, debtor_ico, evidence_id, " +
                    "evidence_version, verified_at, valid_until) " +
                    "VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + INTERVAL '1 hour')",
            ).use { statement ->
                statement.setObject(1, attested.partyId)
                statement.setString(2, facility.id)
                statement.setString(3, ico)
                statement.setObject(4, attested.evidenceId)
                statement.setLong(5, attested.version)
                assertEquals(1, statement.executeUpdate())
            }
        }
    }

    private fun submit(suffix: String, due: LocalDate = LocalDate.parse("2027-01-31")): Receivable =
        service.submitReceivable(
            facility.id,
            ico,
            "$suffix-$seed",
            Money.czk("1000"),
            due,
            "s-$suffix-$seed",
            "alice",
        )

    private fun fundingRequested(suffix: String, due: LocalDate = LocalDate.parse("2027-01-31")): Receivable {
        val invoice = submit(suffix, due)
        service.verify(invoice.id, "alice", "v-$suffix-$seed")
        service.approve(invoice.id, "bob", "p-$suffix-$seed")
        return service.fund(invoice.id, "alice", "u-$suffix-$seed")
    }

    private fun funded(suffix: String, due: LocalDate): Receivable {
        val invoice = fundingRequested(suffix, due)
        service.completeFixtureAccounting(invoice.id)
        return invoice
    }

    private fun overview(): JsonPath = given().get("/overview").then().statusCode(200).extract().jsonPath()
    private fun count(overview: JsonPath, status: String): Int =
        overview.getList<Map<String, Any>>("stages").find { it["status"] == status }?.get("count") as? Int ?: 0
    private fun amount(overview: JsonPath, name: String) = BigDecimal(overview.getString("$name.amount"))
    private fun ids(query: String): List<String> = given().urlEncodingEnabled(false).get("/receivables?$query")
        .then().statusCode(200).extract().jsonPath().getList("items.receivable.id")

    private fun row(path: String, key: String, value: String): Map<String, Any> {
        var offset = 0
        while (true) {
            val page = given().get("$path?limit=100&offset=$offset").then().statusCode(200).extract().jsonPath()
            page.getList<Map<String, Any>>("items").find { it[key] == value }?.let { return it }
            check(page.getBoolean("hasMore")) { "$value is not listed in $path" }
            offset += 100
        }
    }
}
