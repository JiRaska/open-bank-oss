// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.contract

import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.replay.DiffOptions
import com.openbank.libs.product.replay.ProductBehaviourDiff
import com.openbank.libs.product.toolkit.RecordedPortfolio
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.application.RevisionBacktestService
import com.openbank.productcatalog.infrastructure.rest.RevisionBacktestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * API contract of the repricing backtest (ADR-0352 §11.4, openapi.yaml 2.22.0): a draft that raises
 * the savings rate, backtested against the published revision over a recorded portfolio, answers the
 * canonical `behaviour-diff.v1` bytes the library computes for the same inputs, with revision A the
 * published one. Negative cases: read-only and unauthenticated principals, a malformed or over-budget
 * portfolio, another offering's revision, and an offering with nothing published.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
@TestSecurity(user = "test-operator", roles = ["ROLE_OPERATOR"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-admin-ui"),
        Claim(key = "sub", value = "u-op"),
        Claim(key = "preferred_username", value = "test-operator"),
    ],
)
class RevisionBacktestContractTest {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var backtests: RevisionBacktestService

    private val irJson: String = checkNotNull(javaClass.getResourceAsStream("/product-ir/savings-fixed.json"))
        .readBytes().toString(Charsets.UTF_8)
    private val raisedJson: String = irJson.replace("\"rate\": \"0.0250\"", "\"rate\": \"0.0350\"")

    private val portfolio = """
        {"zone":"UTC","accounts":[
          {"id":"acct-1","state":{"currency":"EUR","balance":"2000.00","openedOn":"2026-01-01"},
           "steps":[{"at":"2026-01-10T09:00:00Z","hook":"prePosting",
                     "posting":{"kind":"DEPOSIT","direction":"CREDIT","amount":"500.00"}}]},
          {"id":"acct-2","state":{"currency":"EUR","balance":"10.00","openedOn":"2026-01-01"},"steps":[]}]}
    """.trimIndent()

    private fun backtestBody(portfolio: String = this.portfolio, to: String = "2026-03-31") =
        """{"portfolio":$portfolio,"from":"2026-01-01","to":"$to","materialityThreshold":"0.50"}"""

    @Test
    fun `a draft is backtested against the published revision and answers the library's canonical bytes`() {
        val (offeringId, publishedId) = publishedOffering()
        assertThat(raisedJson).isNotEqualTo(irJson)
        val draftId = createRevision(offeringId, raisedJson)

        val body = Given {
            contentType("application/json")
            body(backtestBody())
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$draftId/backtest")
        } Then {
            statusCode(200)
            contentType("application/json")
            body("schema", equalTo(ProductBehaviourDiff.SCHEMA_ID))
            body("valid", equalTo(true))
            body("identical", equalTo(false))
            body("revisionA.revisionHash", equalTo(ProductIrParser.parse(irJson).revisionHash))
            body("revisionB.revisionHash", equalTo(ProductIrParser.parse(raisedJson).revisionHash))
            body("portfolio.accounts", equalTo(2))
            body("portfolio.seed", equalTo(null))
        } Extract { body().asString() }

        val parsed = RecordedPortfolio.parse(
            portfolio,
            LocalDate.parse("2026-01-01"),
            LocalDate.parse("2026-03-31"),
            RevisionBacktestService.LIMITS,
        )
        val expected = ProductBehaviourDiff(ProductInterpreter(FinanceProductArithmetic)).diff(
            ProductIrParser.parse(irJson),
            ProductIrParser.parse(raisedJson),
            parsed.portfolio,
            parsed.range,
            DiffOptions(BigDecimal("0.50")),
        ).canonicalJson
        assertThat(body).isEqualTo(expected)
        assertThat(body).contains("\"interest.base\"").contains("acct-1")

        // An explicit baseline equal to the candidate is the identity diff.
        Given {
            contentType("application/json")
            body(backtestBody().replaceFirst("{", """{"baselineRevisionId":"$draftId","""))
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$draftId/backtest")
        } Then {
            statusCode(200)
            body("identical", equalTo(true))
            body("changedAccounts", equalTo(0))
        }
        // The published revision itself is unchanged by any of this.
        Given { this } When { get("/api/v2/revisions/$publishedId") } Then {
            statusCode(200)
            body("state", equalTo("PUBLISHED"))
        }
    }

    @Test
    fun `a malformed, partial or over-budget request is a 400, never a 500`() {
        val (offeringId, _) = publishedOffering()
        val draftId = createRevision(offeringId, raisedJson)
        val scheduledStep = portfolio.replace(
            """"hook":"prePosting",""",
            """"hook":"scheduled","tag":"ACCRUAL",""",
        )
        val bodies = listOf(
            """{"from":"2026-01-01","to":"2026-03-31"}""",
            """{"portfolio":$portfolio,"to":"2026-03-31"}""",
            """{"portfolio":$portfolio,"from":"01/01/2026","to":"2026-03-31"}""",
            """{"portfolio":[],"from":"2026-01-01","to":"2026-03-31"}""",
            backtestBody().replace("\"0.50\"", "\"-1\""),
            backtestBody(scheduledStep),
            backtestBody(to = "2025-12-31"),
            backtestBody(to = "2036-12-31"),
            // A misspelt member must not silently fall back to the default baseline.
            backtestBody().replaceFirst("{", """{"baselineRevisonId":"${UUID.randomUUID()}","""),
            backtestBody().replace("\"0.50\"", "\"1e2\""),
            backtestBody().replace("\"0.50\"", "\".5\""),
            backtestBody(portfolio.replace("\"500.00\"", "\"-500.00\"")),
            backtestBody(portfolio.replace("DEPOSIT", "INTEREST")),
        )
        for (b in bodies) {
            Given {
                contentType("application/json")
                body(b)
            } When {
                post("/api/v2/offerings/$offeringId/revisions/$draftId/backtest")
            } Then {
                statusCode(400)
            }
        }
    }

    @Test
    fun `every budget is enforced at its real limit over HTTP`() {
        assertThat(RevisionBacktestService.LIMITS).isEqualTo(
            RecordedPortfolio.Limits(
                maxAccounts = 1_000,
                maxRangeDays = 3_660,
                maxAccountDays = 200_000,
                maxPostingsPerAccount = 1_000,
            ),
        )
        assertThat(RevisionBacktestResource.MAX_PORTFOLIO_CHARS).isEqualTo(262_144)
        val (offeringId, _) = publishedOffering()
        val draftId = createRevision(offeringId, raisedJson)
        val step = """{"at":"2026-01-10T09:00:00Z","hook":"prePosting",""" +
            """"posting":{"kind":"DEPOSIT","direction":"CREDIT","amount":"1.00"}}"""
        fun account(i: Int, steps: Int = 0) =
            """{"id":"a$i","state":{"currency":"EUR","balance":"1.00","openedOn":"2026-01-01"},""" +
                """"steps":[${List(steps) { step }.joinToString(",")}]}"""
        fun book(vararg accounts: String) = """{"zone":"UTC","accounts":[${accounts.joinToString(",")}]}"""
        val oversized = book(account(0)).replace("\"UTC\"", "\"UTC\",\"pad\":\"${"x".repeat(262_144)}\"")
        val cases = mapOf(
            "chars" to backtestBody(oversized),
            "accounts" to backtestBody(book(*Array(1_001) { account(it) }), to = "2026-01-01"),
            "account-days" to backtestBody(book(*Array(60) { account(it) }), to = "2036-01-07"),
            "steps" to backtestBody(book(account(0, steps = 1_001))),
        )
        for ((name, body) in cases) {
            val message = Given {
                contentType("application/json")
                body(body)
            } When {
                post("/api/v2/offerings/$offeringId/revisions/$draftId/backtest")
            } Then {
                statusCode(400)
            } Extract { body().asString() }
            assertThat(message).describedAs(name).contains(
                when (name) {
                    "chars" -> "262144"
                    "accounts" -> "1..1000 accounts"
                    "account-days" -> "200000 account-days"
                    else -> "exceeds 1000"
                },
            )
        }
    }

    @Test
    fun `the default baseline is the newest published revision effective now, not a later-dated one`() {
        val (offeringId, _) = publishedOffering()
        val middleJson = irJson.replace("\"rate\": \"0.0250\"", "\"rate\": \"0.0300\"")
        val futureJson = irJson.replace("\"rate\": \"0.0250\"", "\"rate\": \"0.0400\"")
        publish(offeringId, createRevision(offeringId, middleJson))
        publish(offeringId, createRevision(offeringId, futureJson, effectiveFrom = "2099-01-01T00:00:00Z"))
        val draftId = createRevision(offeringId, raisedJson)
        Given {
            contentType("application/json")
            body(backtestBody())
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$draftId/backtest")
        } Then {
            statusCode(200)
            body("revisionA.revisionHash", equalTo(ProductIrParser.parse(middleJson).revisionHash))
        }
    }

    @Test
    @TestSecurity(user = "service-account-openbank-services", roles = ["CATALOG_SCOPE_AUTHOR", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-services"),
            Claim(key = "sub", value = "sa-services"),
            Claim(key = "preferred_username", value = "service-account-openbank-services"),
            Claim(key = "client_id", value = "openbank-services"),
        ],
    )
    fun `a machine client holding the author scope is refused by the service itself`() {
        Given {
            contentType("application/json")
            body(backtestBody())
        } When {
            post("/api/v2/offerings/${UUID.randomUUID()}/revisions/${UUID.randomUUID()}/backtest")
        } Then {
            statusCode(403)
        }
    }

    @Test
    fun `a third concurrent backtest is answered 429 with Retry-After while two hold the permits`() {
        val (offeringId, _) = publishedOffering()
        val draftId = createRevision(offeringId, raisedJson)
        val entered = CountDownLatch(RevisionBacktestService.MAX_CONCURRENT)
        val release = CountDownLatch(1)
        val original = backtests.engine
        backtests.engine = RevisionBacktestService.Engine { _, _, _, _, _ ->
            entered.countDown()
            check(release.await(60, TimeUnit.SECONDS)) { "test latch never released" }
            """{"held":true}"""
        }
        val pool = Executors.newFixedThreadPool(RevisionBacktestService.MAX_CONCURRENT)
        try {
            val held = List(RevisionBacktestService.MAX_CONCURRENT) {
                pool.submit<Int> { backtestStatus(offeringId, draftId) }
            }
            assertThat(entered.await(60, TimeUnit.SECONDS)).isTrue()
            Given {
                contentType("application/json")
                body(backtestBody())
            } When {
                post("/api/v2/offerings/$offeringId/revisions/$draftId/backtest")
            } Then {
                statusCode(429)
                header("Retry-After", equalTo("5"))
                body("error", equalTo("TOO_MANY_REQUESTS"))
            }
            release.countDown()
            assertThat(held.map { it.get(60, TimeUnit.SECONDS) }).containsOnly(200)
        } finally {
            release.countDown()
            backtests.engine = original
            pool.shutdownNow()
        }
        assertThat(backtests.availablePermits).isEqualTo(RevisionBacktestService.MAX_CONCURRENT)
    }

    /** Status of one backtest call from a worker thread, with the class's human-staff identity. */
    private fun backtestStatus(offeringId: UUID, draftId: UUID): Int = Given {
        contentType("application/json")
        body(backtestBody())
    } When {
        post("/api/v2/offerings/$offeringId/revisions/$draftId/backtest")
    } Extract { statusCode() }

    @Test
    fun `another offering's revision is not found and an offering with nothing published has no baseline`() {
        val (offeringId, _) = publishedOffering()
        // One open draft per offering: the foreign draft is the one draftOnly created.
        val (otherOffering, foreignDraft) = draftOnly(raisedJson)
        Given {
            contentType("application/json")
            body(backtestBody())
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$foreignDraft/backtest")
        } Then {
            statusCode(404)
        }
        Given {
            contentType("application/json")
            body(backtestBody())
        } When {
            post("/api/v2/offerings/$otherOffering/revisions/$foreignDraft/backtest")
        } Then {
            statusCode(404)
        }
    }

    @Test
    fun `a revision without product IR cannot be replayed`() {
        val (offeringId, _) = publishedOffering()
        val plain = createRevision(offeringId, behaviour = null)
        Given {
            contentType("application/json")
            body(backtestBody())
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$plain/backtest")
        } Then {
            statusCode(409)
            body("code", equalTo("CATALOG_CONFLICT"))
        }
    }

    @Test
    @TestSecurity(user = "catalog-reader", roles = ["CATALOG_SCOPE_READ"])
    fun `a read-only principal is forbidden`() {
        Given {
            contentType("application/json")
            body(backtestBody())
        } When {
            post("/api/v2/offerings/${UUID.randomUUID()}/revisions/${UUID.randomUUID()}/backtest")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity
    fun `an anonymous caller is unauthorized`() {
        Given {
            contentType("application/json")
            body(backtestBody())
        } When {
            post("/api/v2/offerings/${UUID.randomUUID()}/revisions/${UUID.randomUUID()}/backtest")
        } Then {
            statusCode(401)
        }
    }

    /** An offering whose first revision carries the savings IR and is published through publish-ir. */
    private fun publishedOffering(): Pair<UUID, UUID> {
        val (offeringId, revisionId) = draftOnly(irJson)
        publish(offeringId, revisionId)
        return offeringId to revisionId
    }

    private fun publish(offeringId: UUID, revisionId: UUID) {
        setMaker(revisionId, "independent-ir-author")
        val reviewSha256 = Given { this } When {
            post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish-simulation")
        } Then {
            statusCode(200)
        } Extract {
            path<String>("reviewSha256")
        }
        Given {
            contentType("application/json")
            body(
                mapOf(
                    "reason" to "baseline for backtest",
                    "simulationAcknowledgement" to mapOf("reason" to "backtest fixture"),
                    "simulationReviewSha256" to reviewSha256,
                ),
            )
            header("If-Match", "\"0\"")
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish-ir")
        } Then {
            statusCode(200)
        }
    }

    private fun draftOnly(behaviour: String): Pair<UUID, UUID> {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        val specificationId = UUID.fromString(
            Given {
                contentType("application/json")
                body("""{"code":"SAV_BT_$suffix","schemaRef":{"id":"org.openbank.banking.deposit","version":2}}""")
            } When {
                post("/api/v2/specifications")
            } Then {
                statusCode(201)
            } Extract { jsonPath().getString("id") },
        )
        val offeringId = UUID.fromString(
            Given {
                contentType("application/json")
                body("""{"specificationId":"$specificationId","code":"SAV_BT_${suffix}_CZ","market":$MARKET}""")
            } When {
                post("/api/v2/offerings")
            } Then {
                statusCode(201)
            } Extract { jsonPath().getString("id") },
        )
        return offeringId to createRevision(offeringId, behaviour)
    }

    private fun createRevision(offeringId: UUID, behaviour: String?, effectiveFrom: String? = null): UUID =
        UUID.fromString(
            Given {
                contentType("application/json")
                body(
                    """{"schemaRef":{"id":"org.openbank.banking.deposit","version":2},""" +
                        """"name":{"en":"Savings backtest"},"attributes":$DEPOSIT_ATTRIBUTES""" +
                        (behaviour?.let { ""","behaviour":$it""" } ?: "") +
                        (effectiveFrom?.let { ""","effectiveFrom":"$it"""" } ?: "") + "}",
                )
            } When {
                post("/api/v2/offerings/$offeringId/revisions")
            } Then {
                statusCode(201)
            } Extract { jsonPath().getString("id") },
        )

    private fun setMaker(revisionId: UUID, maker: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE catalog_revisions SET maker_id = ? WHERE id = ?").use { statement ->
                statement.setString(1, maker)
                statement.setObject(2, revisionId)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
        }
    }

    private companion object {
        const val MARKET = """{"countries":["CZ"],"channels":["WEB"],"locales":["cs-CZ"]}"""
        const val DEPOSIT_ATTRIBUTES =
            """{"currency":"CZK","productType":"SAVINGS","interest":{"rateType":"FIXED","dayCount":"ACT_365","payoutFrequency":"MONTHLY","annualRate":"0.0425"}}"""
    }
}
