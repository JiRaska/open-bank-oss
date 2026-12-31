// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.port.out.VerifiedCompany
import com.openbank.factoring.application.port.out.VerifiedCompanyDirectory
import io.quarkus.test.InjectMock
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.hamcrest.CoreMatchers.equalTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** The installed grant provider behind the real route, token principal and database. */
@QuarkusTest
@TestProfile(CustomerReadGrantIT.Grants::class)
@QuarkusTestResource(FactoringPostgresResource::class, restrictToAnnotatedClass = true)
@TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-edge"),
        Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        Claim(key = "sub", value = "edge-service-account"),
    ],
)
class CustomerReadGrantIT {
    class Grants : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            "openbank.factoring.customer-read-grants" to "$ACTOR:$BUSINESS:$FACILITY:$CASE",
        )
    }

    @InjectMock
    lateinit var companies: VerifiedCompanyDirectory

    @Inject
    lateinit var dataSource: DataSource

    @BeforeEach
    fun seed() {
        RestAssured.basePath = "/api/v1/factoring/customer/receivables"
        attest(CASE)
        val limits = "INSERT INTO factoring_debtor_limits (debtor_ico, credit_limit, updated_at) " +
            "VALUES ('12345678', 900000, now()) ON CONFLICT DO NOTHING"
        dataSource.connection.use { connection ->
            connection.createStatement().use { sql ->
                sql.execute(limits)
                for ((facility, seller) in listOf(FACILITY to "granted-seller", OTHER to "other-seller")) {
                    sql.execute(
                        "INSERT INTO factoring_facilities (id, seller_id, credit_limit, advance_rate, fee_rate, " +
                            "created_at) VALUES ('$facility', '$seller', 500000, 0.8, 0.01, now()) " +
                            "ON CONFLICT DO NOTHING",
                    )
                    sql.execute(
                        "INSERT INTO factoring_receivables (id, facility_id, seller_id, debtor_ico, invoice_number, " +
                            "invoice_key, original_value, outstanding_value, funded_amount, collected_amount, " +
                            "credited_amount, recourse_amount, due_date, status, created_at) VALUES " +
                            "('inv-$seller', '$facility', '$seller', '12345678', 'FV-1', 'FV-1', 1000, 1000, 0, 0, " +
                            "0, 0, '2027-01-31', 'VERIFIED', now()) ON CONFLICT DO NOTHING",
                    )
                }
            }
        }
    }

    private fun attest(case: String?) {
        val company = case?.let { VerifiedCompany(BUSINESS, UUID.fromString(it), "00000001", Instant.EPOCH, 0) }
        Mockito.`when`(companies.resolve(BUSINESS)).thenReturn(company)
    }

    private fun read(path: String = "", actor: Any = ACTOR, business: Any = BUSINESS) = given()
        .header("X-Customer-Party-Id", business.toString())
        .header("X-Factoring-Actor-Id", actor.toString())
        .get(path).then()

    @Test
    fun `the granted company sees its own invoice and estimate and nobody else's`() {
        read().statusCode(200)
            .body("items.size()", equalTo(1))
            .body("items[0].id", equalTo("inv-granted-seller"))
            .body("items[0].originalValue", equalTo("1000.00"))
        read("/inv-granted-seller/estimate").statusCode(200)
            .body("available", equalTo(true))
            .body("advance", equalTo("800.00"))
        read("/inv-other-seller/estimate").statusCode(404)
    }

    @Test
    fun `another person, another company and withdrawn KYB evidence are refused`() {
        // Without this the refusals below would also pass on a route that is closed to everyone.
        read().statusCode(200)
        read(actor = UUID.randomUUID()).statusCode(403)
        read(business = UUID.randomUUID()).statusCode(403)
        attest(UUID.randomUUID().toString())
        read().statusCode(403)
        attest(null)
        read().statusCode(403)
    }

    private companion object {
        val ACTOR: UUID = UUID.fromString("00000000-0000-4000-8000-00000000000a")
        val BUSINESS: UUID = UUID.fromString("00000000-0000-4000-8000-00000000000b")
        const val CASE = "00000000-0000-4000-8000-00000000000c"
        const val FACILITY = "00000000-0000-4000-8000-00000000000d"
        const val OTHER = "00000000-0000-4000-8000-00000000000e"
    }
}
