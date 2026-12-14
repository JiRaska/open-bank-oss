// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.contract

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.Instruction
import com.openbank.libs.product.ir.InstructionCanonical
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.replay.ProductReplay
import com.openbank.libs.product.replay.ReplayListener
import com.openbank.libs.product.toolkit.ProductToolkit
import com.openbank.libs.product.toolkit.RecordedPortfolio
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.application.RevisionBacktestService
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
import io.restassured.path.json.JsonPath
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * API contract of the per-rule explain (ADR-0352 phase 5, openapi.yaml 2.24.0): one account of a
 * recorded history replayed under a revision answers the canonical `openbank.product-explain.v1`
 * trace, every instruction carrying the `ruleId` that emitted it and that rule's IR pointer, computed
 * by the library's replay (never re-derived here). Negative cases mirror the backtest's.
 *
 * Shares its fixtures with the contract of the repricing backtest (ADR-0352 §11.4, openapi.yaml 2.22.0): a draft that raises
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
class RevisionExplainContractTest {

    @Inject
    lateinit var backtests: RevisionBacktestService

    @Inject
    lateinit var dataSource: DataSource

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

    private fun explainBody(portfolio: String = this.portfolio, accountId: String = "acct-1") =
        """{"portfolio":$portfolio,"accountId":"$accountId","from":"2026-01-01","to":"2026-03-31"}"""

    @Test
    fun `explain answers the rule trace of one account, each instruction tied to its IR rule`() {
        val (offeringId, _) = publishedOffering()
        val draftId = createRevision(offeringId, raisedJson)
        val body = Given {
            contentType("application/json")
            body(explainBody())
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$draftId/explain")
        } Then {
            statusCode(200)
            contentType("application/json")
            body("schema", equalTo(RevisionBacktestService.EXPLAIN_SCHEMA))
            body("accountId", equalTo("acct-1"))
            body("revisionHash", equalTo(ProductIrParser.parse(raisedJson).revisionHash))
        } Extract { body().asString() }

        val ir = ProductIrParser.parse(raisedJson)
        val paths = ProductToolkit.ruleIdPaths(ir)
        val (expectedTrace, fired) = libraryTrace(ir)
        // Non-vacuous: the replay really emitted interest postings and schedules, on real days.
        assertThat(fired.keys).contains("interest.base", "open.schedule-accrual")
        assertThat(expectedTrace.map { it["on"] }).contains("2026-01-01", "2026-01-31")
        // The whole document, byte for byte: every `on` date, instruction type, amount and pointer.
        val expected = CanonicalJson.write(
            mapOf(
                "schema" to RevisionBacktestService.EXPLAIN_SCHEMA,
                "productCode" to ir.productCode,
                "revisionHash" to ir.revisionHash,
                "accountId" to "acct-1",
                "from" to "2026-01-01",
                "to" to "2026-03-31",
                "trace" to expectedTrace,
                "rules" to fired,
            ),
        )
        assertThat(body).isEqualTo(expected)
        assertThat(body).doesNotContain("acct-2")

        val json = JsonPath.from(body)
        val instructions = json.getList<Map<String, Any?>>("trace.instructions.flatten()")
        assertThat(instructions).isNotEmpty()
        assertThat(instructions.map { it["type"] }).contains("POST", "SCHEDULE")
        assertThat(instructions.filter { it["type"] == "POST" }.flatMap { it["lines"] as List<*> })
            .allSatisfy { assertThat((it as Map<*, *>)["amount"] as String).matches("^-?[0-9]+\\.[0-9]{12}$") }
        instructions.forEach {
            val pointer = it["irPath"]
            assertThat(pointer).describedAs("irPath of ${it["ruleId"]}").isNotNull().isEqualTo(paths[it["ruleId"]])
            assertThat(pointer as String).startsWith("/")
        }
        json.getMap<String, String?>("rules").forEach { (rule, pointer) ->
            assertThat(pointer).describedAs(rule).isNotNull().isEqualTo(paths[rule])
        }
    }

    /** The trace the library's own replay produces for acct-1 of [portfolio]: never re-derived here. */
    private fun libraryTrace(ir: ProductRevisionIr): Pair<List<Map<String, Any?>>, Map<String, String?>> {
        val parsed = RecordedPortfolio.parse(
            portfolio,
            LocalDate.parse("2026-01-01"),
            LocalDate.parse("2026-03-31"),
            RevisionBacktestService.LIMITS,
        )
        val paths = ProductToolkit.ruleIdPaths(ir)
        val expectedTrace = mutableListOf<Map<String, Any?>>()
        val fired = sortedMapOf<String, String?>()
        ProductReplay(ProductInterpreter(FinanceProductArithmetic)).run(
            ir,
            parsed.portfolio.copy(accounts = parsed.portfolio.accounts.filter { it.id == "acct-1" }),
            parsed.range,
            object : ReplayListener {
                override fun onInstructions(
                    accountId: String,
                    on: LocalDate,
                    currency: String,
                    instructions: List<Instruction>,
                ) {
                    if (instructions.isEmpty()) return
                    expectedTrace += mapOf(
                        "on" to on.toString(),
                        "instructions" to instructions.map {
                            fired[it.ruleId] = paths[it.ruleId]
                            InstructionCanonical.tree(it) + ("irPath" to paths[it.ruleId])
                        },
                    )
                }
            },
        )
        return expectedTrace to fired
    }

    @Test
    fun `a third concurrent explain is answered 429 with Retry-After by the shared mapper`() {
        val (offeringId, _) = publishedOffering()
        val draftId = createRevision(offeringId, raisedJson)
        val entered = CountDownLatch(RevisionBacktestService.MAX_CONCURRENT)
        val release = CountDownLatch(1)
        val original = backtests.explainEngine
        backtests.explainEngine = RevisionBacktestService.ExplainEngine { _, _, _, _ ->
            entered.countDown()
            check(release.await(60, TimeUnit.SECONDS)) { "test latch never released" }
        }
        val pool = Executors.newFixedThreadPool(RevisionBacktestService.MAX_CONCURRENT)
        try {
            val held = List(RevisionBacktestService.MAX_CONCURRENT) {
                pool.submit<Int> { explainStatus(offeringId, draftId) }
            }
            assertThat(entered.await(60, TimeUnit.SECONDS)).isTrue()
            Given {
                contentType("application/json")
                body(explainBody())
            } When {
                post("/api/v2/offerings/$offeringId/revisions/$draftId/explain")
            } Then {
                statusCode(429)
                header("Retry-After", equalTo("5"))
                body("error", equalTo("TOO_MANY_REQUESTS"))
                body("code", equalTo("RATE_LIMIT_EXCEEDED"))
            }
            release.countDown()
            assertThat(held.map { it.get(60, TimeUnit.SECONDS) }).containsOnly(200)
        } finally {
            release.countDown()
            backtests.explainEngine = original
            pool.shutdownNow()
        }
        assertThat(backtests.availablePermits).isEqualTo(RevisionBacktestService.MAX_CONCURRENT)
    }

    private fun explainStatus(offeringId: UUID, draftId: UUID): Int = Given {
        contentType("application/json")
        body(explainBody())
    } When {
        post("/api/v2/offerings/$offeringId/revisions/$draftId/explain")
    } Extract { statusCode() }

    @Test
    fun `explain refuses an unknown account, an unknown member and a missing account id with 400`() {
        val (offeringId, _) = publishedOffering()
        val draftId = createRevision(offeringId, raisedJson)
        val bodies = listOf(
            explainBody(accountId = "acct-404"),
            explainBody().replaceFirst("{", """{"baselineRevisionId":"${UUID.randomUUID()}","""),
            """{"portfolio":$portfolio,"from":"2026-01-01","to":"2026-03-31"}""",
            explainBody(accountId = ""),
            explainBody(portfolio.replace("DEPOSIT", "INTEREST")),
            // The backtest's negatives: missing portfolio, malformed or missing dates, non-object body.
            """{"accountId":"acct-1","from":"2026-01-01","to":"2026-03-31"}""",
            """{"portfolio":[],"accountId":"acct-1","from":"2026-01-01","to":"2026-03-31"}""",
            """{"portfolio":$portfolio,"accountId":"acct-1","to":"2026-03-31"}""",
            """{"portfolio":$portfolio,"accountId":"acct-1","from":"2026-01-01"}""",
            """{"portfolio":$portfolio,"accountId":"acct-1","from":"01/01/2026","to":"2026-03-31"}""",
            """{"portfolio":$portfolio,"accountId":"acct-1","from":"2026-01-01","to":"31.03.2026"}""",
            """{"portfolio":$portfolio,"accountId":7,"from":"2026-01-01","to":"2026-03-31"}""",
            "[]",
            "\"explain\"",
        )
        for (b in bodies) {
            Given {
                contentType("application/json")
                body(b)
            } When {
                post("/api/v2/offerings/$offeringId/revisions/$draftId/explain")
            } Then {
                statusCode(400)
            }
        }
    }

    @Test
    fun `explain enforces the backtest's budgets at their real limits with 400`() {
        val (offeringId, _) = publishedOffering()
        val draftId = createRevision(offeringId, raisedJson)
        fun account(i: Int) =
            """{"id":"a$i","state":{"currency":"EUR","balance":"1.00","openedOn":"2026-01-01"},"steps":[]}"""
        fun book(vararg accounts: String) = """{"zone":"UTC","accounts":[${accounts.joinToString(",")}]}"""
        fun body(portfolio: String, to: String) =
            """{"portfolio":$portfolio,"accountId":"a0","from":"2026-01-01","to":"$to"}"""
        val oversized = book(account(0)).replace("\"UTC\"", "\"UTC\",\"pad\":\"${"x".repeat(262_144)}\"")
        val cases = mapOf(
            "262144" to body(oversized, "2026-03-31"),
            "3660" to body(book(account(0)), "2036-12-31"),
            "200000 account-days" to body(book(*Array(60) { account(it) }), "2036-01-07"),
        )
        for ((expected, b) in cases) {
            val message = Given {
                contentType("application/json")
                body(b)
            } When {
                post("/api/v2/offerings/$offeringId/revisions/$draftId/explain")
            } Then {
                statusCode(400)
            } Extract { body().asString() }
            assertThat(message).describedAs(expected).contains(expected)
        }
    }

    @Test
    fun `explain of another offering's revision is 404 and of a revision without IR is 409`() {
        val (offeringId, _) = publishedOffering()
        val (_, foreignDraft) = draftOnly(raisedJson)
        Given {
            contentType("application/json")
            body(explainBody())
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$foreignDraft/explain")
        } Then {
            statusCode(404)
        }
        val (plainOffering, _) = publishedOffering()
        val plain = createRevision(plainOffering, behaviour = null)
        Given {
            contentType("application/json")
            body(explainBody())
        } When {
            post("/api/v2/offerings/$plainOffering/revisions/$plain/explain")
        } Then {
            statusCode(409)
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
    fun `a machine client holding the author scope is refused explain by the service itself`() {
        Given {
            contentType("application/json")
            body(explainBody())
        } When {
            post("/api/v2/offerings/${UUID.randomUUID()}/revisions/${UUID.randomUUID()}/explain")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity(user = "catalog-reader", roles = ["CATALOG_SCOPE_READ"])
    fun `a read-only principal is forbidden explain`() {
        Given {
            contentType("application/json")
            body(explainBody())
        } When {
            post("/api/v2/offerings/${UUID.randomUUID()}/revisions/${UUID.randomUUID()}/explain")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity
    fun `an anonymous caller is unauthorized for explain`() {
        Given {
            contentType("application/json")
            body(explainBody())
        } When {
            post("/api/v2/offerings/${UUID.randomUUID()}/revisions/${UUID.randomUUID()}/explain")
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
        Given {
            contentType("application/json")
            body("""{"reason":"baseline for backtest"}""")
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
