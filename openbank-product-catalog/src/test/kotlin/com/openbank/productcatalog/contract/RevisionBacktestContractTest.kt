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

    private fun request(portfolio: String = this.portfolio, to: String = "2026-03-31") =
        """{"portfolio":$portfolio,"from":"2026-01-01","to":"$to","materialityThreshold":"0.50"}"""

    @Test
    fun `a draft is backtested against the published revision and answers the library's canonical bytes`() {
        val (offeringId, publishedId) = publishedOffering()
        assertThat(raisedJson).isNotEqualTo(irJson)
        val draftId = createRevision(offeringId, raisedJson)

        val body = Given {
            contentType("application/json")
            body(request())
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
            body(request().replaceFirst("{", """{"baselineRevisionId":"$draftId","""))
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
            request().replace("\"0.50\"", "\"-1\""),
            request(scheduledStep),
            request(to = "2025-12-31"),
            request(to = "2036-12-31"),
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
    fun `another offering's revision is not found and an offering with nothing published has no baseline`() {
        val (offeringId, _) = publishedOffering()
        val (otherOffering, _) = draftOnly(irJson)
        val foreignDraft = createRevision(otherOffering, raisedJson)
        Given {
            contentType("application/json")
            body(request())
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$foreignDraft/backtest")
        } Then {
            statusCode(404)
        }
        Given {
            contentType("application/json")
            body(request())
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
            body(request())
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
            body(request())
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
            body(request())
        } When {
            post("/api/v2/offerings/${UUID.randomUUID()}/revisions/${UUID.randomUUID()}/backtest")
        } Then {
            statusCode(401)
        }
    }

    /** An offering whose first revision carries the savings IR and is published through publish-ir. */
    private fun publishedOffering(): Pair<UUID, UUID> {
        val (offeringId, revisionId) = draftOnly(irJson)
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
        return offeringId to revisionId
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

    private fun createRevision(offeringId: UUID, behaviour: String?): UUID = UUID.fromString(
        Given {
            contentType("application/json")
            body(
                """{"schemaRef":{"id":"org.openbank.banking.deposit","version":2},""" +
                    """"name":{"en":"Savings backtest"},"attributes":$DEPOSIT_ATTRIBUTES""" +
                    (behaviour?.let { ""","behaviour":$it""" } ?: "") + "}",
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
