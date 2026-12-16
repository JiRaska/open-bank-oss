// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.contract

import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.application.BacktestBusyException
import com.openbank.productcatalog.application.CatalogConflictException
import com.openbank.productcatalog.application.GenericCatalogService
import com.openbank.productcatalog.application.PublishSimulationEvidence
import com.openbank.productcatalog.application.PublishSimulationGate
import com.openbank.productcatalog.application.ReplayPermits
import com.openbank.productcatalog.application.port.out.GenericCatalogRepository
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import io.smallrye.mutiny.Uni
import io.vertx.core.Vertx
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.greaterThan
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.coroutines.CoroutineContext

/**
 * ADR-0352 §11.4 / phase 5 simulation gate over HTTP and a real database (openapi.yaml 2.25.0):
 * publish-ir simulates every IR publication over the server-side synthetic portfolio, refuses an
 * invalid simulation, refuses a reprice that moves any holding unless the checker acknowledges it,
 * refuses evidence whose baseline moved before the publishing transaction, and records the verdict
 * plus the acknowledgement in the same transaction. Each refusal leaves the draft a draft and
 * records nothing.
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
class RevisionPublishGateContractTest {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var gate: PublishSimulationGate

    @Inject
    lateinit var catalog: GenericCatalogService

    @Inject
    lateinit var permits: ReplayPermits

    @Inject
    lateinit var repository: GenericCatalogRepository

    private val irJson: String = checkNotNull(javaClass.getResourceAsStream("/product-ir/savings-fixed.json"))
        .readBytes().toString(Charsets.UTF_8)
    private val raisedJson: String = irJson.replace("\"rate\": \"0.0250\"", "\"rate\": \"0.0350\"")

    /** The same savings product without its `onParameterChange` hook: a change for new contracts only. */
    private val newContractsJson: String = irJson.replace(Regex(""",\s*"onParameterChange": \[[^\]]*\]"""), "")
    private val newContractsRaisedJson: String =
        newContractsJson.replace("\"rate\": \"0.0250\"", "\"rate\": \"0.0350\"")

    @Test
    fun `a first publication records a valid FIRST_PUBLISH verdict and needs no acknowledgement`() {
        val (offeringId, revisionId) = publishedOffering()
        Given { this } When {
            get("/api/v2/offerings/$offeringId/revisions/$revisionId/simulation-evidence")
        } Then {
            statusCode(200)
            body("revisionId", equalTo(revisionId.toString()))
            body("verdict.kind", equalTo("FIRST_PUBLISH"))
            body("verdict.valid", equalTo(true))
            body("verdict.acknowledgementRequired", equalTo(false))
            body("verdict.baselineHash", nullValue())
            body("verdict.candidateHash", equalTo(ProductIrParser.parse(irJson).revisionHash))
            body("verdict.portfolioSize", equalTo(PublishSimulationGate.PORTFOLIO_SIZE))
            body("acknowledgedBy", nullValue())
        }
    }

    @Test
    fun `a reprice that moves holdings is refused without an acknowledgement and recorded with one`() {
        val (offeringId, publishedId) = publishedOffering()
        val draftId = createRevision(offeringId, raisedJson)
        setMaker(draftId, "independent-ir-author")
        val reviewSha256 = Given { this } When {
            post("/api/v2/offerings/$offeringId/revisions/$draftId/publish-simulation")
        } Then {
            statusCode(200)
            body("kind", equalTo("REPRICE"))
            body("acknowledgementRequired", equalTo(true))
            body("changedAccounts", greaterThan(0))
            body("baselineRevisionId", equalTo(publishedId.toString()))
        } Extract {
            path<String>("reviewSha256")
        }
        publishIr(offeringId, draftId, """{"reason":"rate rise"}""") Then {
            statusCode(422)
            body("code", equalTo("PRODUCT_SIMULATION_ACKNOWLEDGEMENT_REQUIRED"))
        }
        assertDraftWithoutEvidence(offeringId, draftId)
        // A blank acknowledgement is no acknowledgement.
        publishIr(offeringId, draftId, """{"reason":"rate rise","simulationAcknowledgement":{"reason":" "}}""") Then {
            statusCode(400)
        }
        assertDraftWithoutEvidence(offeringId, draftId)

        val acknowledgement =
            """{"reason":"rate rise","simulationAcknowledgement":{"reason":"moves reviewed with treasury"}}"""
        publishIr(offeringId, draftId, acknowledgement) Then {
            statusCode(422)
            body("code", equalTo("PRODUCT_SIMULATION_ACKNOWLEDGEMENT_REQUIRED"))
        }
        assertStaleReviewRefused(offeringId, draftId, acknowledgement)
        publishIr(offeringId, draftId, bindReview(acknowledgement, reviewSha256)) Then {
            statusCode(200)
            body("state", equalTo("PUBLISHED"))
        }
        Given { this } When {
            get("/api/v2/offerings/$offeringId/revisions/$draftId/simulation-evidence")
        } Then {
            statusCode(200)
            body("verdict.kind", equalTo("REPRICE"))
            body("verdict.acknowledgementRequired", equalTo(true))
            body("verdict.baselineRevisionId", equalTo(publishedId.toString()))
            body("verdict.baselineHash", equalTo(ProductIrParser.parse(irJson).revisionHash))
            body("verdict.candidateHash", equalTo(ProductIrParser.parse(raisedJson).revisionHash))
            body("acknowledgementReason", equalTo("moves reviewed with treasury"))
            body("verdict.reviewSha256", equalTo(reviewSha256))
        }
        assertThat(acknowledgedBy(draftId)).isNotBlank()
    }

    @Test
    fun `an identical revision publishes without an acknowledgement and its evidence says so`() {
        val (offeringId, _) = publishedOffering()
        val draftId = createRevision(offeringId, irJson)
        setMaker(draftId, "independent-ir-author")
        publishIr(offeringId, draftId, """{"reason":"re-issue"}""") Then { statusCode(200) }
        Given { this } When {
            get("/api/v2/offerings/$offeringId/revisions/$draftId/simulation-evidence")
        } Then {
            statusCode(200)
            body("verdict.identical", equalTo(true))
            body("verdict.changedAccounts", equalTo(0))
            body("verdict.acknowledgementRequired", equalTo(false))
        }
    }

    @Test
    fun `an invalid simulation is refused even when acknowledged`() {
        val (offeringId, draftId) = draftOnly(irJson)
        setMaker(draftId, "independent-ir-author")
        val original = gate.engine
        gate.engine = PublishSimulationGate.Engine { _, _, _, _ ->
            PublishSimulationGate.Outcome(false, false, 0, 0, "{}")
        }
        try {
            publishIr(
                offeringId,
                draftId,
                """{"reason":"first","simulationAcknowledgement":{"reason":"ignore it"}}""",
            ) Then {
                statusCode(422)
                body("code", equalTo("PRODUCT_SIMULATION_INVALID"))
            }
        } finally {
            gate.engine = original
        }
        assertDraftWithoutEvidence(offeringId, draftId)
    }

    @Test
    fun `with every replay permit taken publish-ir answers 429 with Retry-After, not an out-of-memory`() {
        val (offeringId, draftId) = draftOnly(irJson)
        setMaker(draftId, "independent-ir-author")
        repeat(ReplayPermits.MAX_CONCURRENT) { permits.acquire() }
        try {
            publishIr(offeringId, draftId, """{"reason":"first"}""") Then {
                statusCode(429)
                header("Retry-After", equalTo(BacktestBusyException.RETRY_AFTER_SECONDS.toString()))
                body("code", equalTo("RATE_LIMIT_EXCEEDED"))
            }
        } finally {
            repeat(ReplayPermits.MAX_CONCURRENT) { permits.release() }
        }
        assertThat(permits.available).isEqualTo(ReplayPermits.MAX_CONCURRENT)
        assertDraftWithoutEvidence(offeringId, draftId)
    }

    @Test
    fun `a change for new contracts whose outcomes differ is refused without an acknowledgement`() {
        val (offeringId, firstId) = draftOnly(newContractsJson)
        publish(offeringId, firstId)
        val draftId = createRevision(offeringId, newContractsRaisedJson)
        setMaker(draftId, "independent-ir-author")
        publishIr(offeringId, draftId, """{"reason":"new contracts earn more"}""") Then {
            statusCode(422)
            body("code", equalTo("PRODUCT_SIMULATION_ACKNOWLEDGEMENT_REQUIRED"))
        }
        assertDraftWithoutEvidence(offeringId, draftId)
        publishReview(offeringId, draftId, "new contracts earn more", "priced for new savers") Then {
            statusCode(200)
        }
        Given { this } When {
            get("/api/v2/offerings/$offeringId/revisions/$draftId/simulation-evidence")
        } Then {
            statusCode(200)
            body("verdict.kind", equalTo("NEW_CONTRACTS"))
            body("verdict.identical", equalTo(false))
            body("verdict.acknowledgementRequired", equalTo(true))
        }
    }

    @Test
    fun `the repository refuses an IR-bearing publication without its own simulation evidence`() {
        val (offeringId, draftId) = draftOnly(irJson)
        setMaker(draftId, "independent-ir-author")
        val missing = conflictOf {
            repository.publishDraft(
                draftId,
                lockVersion(draftId),
                "test-operator",
                "direct",
                "0".repeat(64),
                Instant.now(),
            )
        }
        assertThat(missing.message).contains("only with simulation evidence")
        val foreign = PublishSimulationEvidence(
            id = UUID.randomUUID(),
            revisionId = UUID.randomUUID(),
            verdict = gate.evaluate(offeringId, ProductIrParser.parse(irJson), null, null, "EUR"),
            acknowledgement = null,
            recordedAt = Instant.now(),
        )
        val mismatched = conflictOf {
            repository.publishDraft(
                draftId,
                lockVersion(draftId),
                "test-operator",
                "direct",
                "0".repeat(64),
                Instant.now(),
                simulation = foreign,
            )
        }
        assertThat(mismatched.message).contains("does not belong to this revision")
        assertDraftWithoutEvidence(offeringId, draftId)
    }

    @Test
    fun `recorded evidence cannot be updated or deleted, even over a direct database session`() {
        val (offeringId, revisionId) = draftOnly(irJson)
        publish(offeringId, revisionId)
        dataSource.connection.use { c ->
            for (sql in listOf(
                "UPDATE catalog_publish_simulation_evidence SET changed_accounts = 0 WHERE revision_id = ?",
                "DELETE FROM catalog_publish_simulation_evidence WHERE revision_id = ?",
            )) {
                val failure = runCatching {
                    c.prepareStatement(sql).use { st ->
                        st.setObject(1, revisionId)
                        st.executeUpdate()
                    }
                }.exceptionOrNull()
                assertThat(failure).describedAs(sql).isNotNull().hasMessageContaining("append-only")
            }
        }
        assertThat(acknowledgedBy(revisionId)).isNull()
        Given { this } When {
            get("/api/v2/offerings/$offeringId/revisions/$revisionId/simulation-evidence")
        } Then {
            statusCode(200)
        }
    }

    @Test
    fun `evidence whose baseline moved before the publishing transaction is refused as stale`() {
        val (offeringId, publishedId) = publishedOffering()
        val draftId = createRevision(offeringId, raisedJson)
        setMaker(draftId, "independent-ir-author")
        val reviewSha256 = previewReview(offeringId, draftId)
        val original = catalog.beforePublishTransaction
        // A concurrent change of the baseline, in the window between verdict and commit: the published
        // revision stops being effective (triggers bypassed for this one session only).
        catalog.beforePublishTransaction = {
            dataSource.connection.use { c ->
                c.createStatement().use { it.execute("SET session_replication_role = replica") }
                c.prepareStatement(
                    "UPDATE catalog_revisions SET effective_from = now() - interval '2 days', " +
                        "effective_to = now() - interval '1 day' WHERE id = ?",
                )
                    .use { st ->
                        st.setObject(1, publishedId)
                        assertThat(st.executeUpdate()).isEqualTo(1)
                    }
                c.createStatement().use { it.execute("SET session_replication_role = origin") }
            }
        }
        try {
            publishIr(
                offeringId,
                draftId,
                reviewedBody("rate rise", "reviewed", reviewSha256),
            ) Then {
                statusCode(409)
                body("code", equalTo("PRODUCT_SIMULATION_STALE"))
            }
        } finally {
            catalog.beforePublishTransaction = original
        }
        assertDraftWithoutEvidence(offeringId, draftId)
    }

    @Test
    fun `a future-dated draft is simulated against the revision it supersedes, not the one effective now`() {
        val (offeringId, currentId) = publishedOffering()
        val now = Instant.now()
        // B is scheduled between now and the draft's start; it is the predecessor the draft truncates.
        val scheduledJson = irJson.replace("\"rate\": \"0.0250\"", "\"rate\": \"0.0300\"")
        val scheduledId =
            createRevision(offeringId, scheduledJson, effectiveFrom = now.plus(10, ChronoUnit.DAYS).toString())
        setMaker(scheduledId, "independent-ir-author")
        publishReview(offeringId, scheduledId, "scheduled", "ok") Then
            {
                statusCode(200)
            }
        val draftId = createRevision(offeringId, raisedJson, effectiveFrom = now.plus(20, ChronoUnit.DAYS).toString())
        setMaker(draftId, "independent-ir-author")
        Given { this } When {
            post("/api/v2/offerings/$offeringId/revisions/$draftId/publish-simulation")
        } Then {
            statusCode(200)
            body("baselineRevisionId", equalTo(scheduledId.toString()))
            body("baselineHash", equalTo(ProductIrParser.parse(scheduledJson).revisionHash))
        }
        assertThat(scheduledId).isNotEqualTo(currentId)

        // Evidence bound to B is stale once B no longer precedes the draft's start: refused, even though
        // the revision effective NOW (A) never changed.
        val reviewSha256 = previewReview(offeringId, draftId)
        val original = catalog.beforePublishTransaction
        catalog.beforePublishTransaction = {
            retire(scheduledId, "now() + interval '10 days'", "now() + interval '11 days'")
        }
        try {
            publishIr(offeringId, draftId, reviewedBody("later", "ok", reviewSha256)) Then {
                statusCode(409)
                body("code", equalTo("PRODUCT_SIMULATION_STALE"))
            }
        } finally {
            catalog.beforePublishTransaction = original
        }
        assertDraftWithoutEvidence(offeringId, draftId)
    }

    /** Moves a published revision's effective window, bypassing the immutability triggers for this session only. */
    private fun retire(revisionId: UUID, from: String, to: String) {
        dataSource.connection.use { c ->
            c.createStatement().use { it.execute("SET session_replication_role = replica") }
            val st = c.prepareStatement(
                "UPDATE catalog_revisions SET effective_from = $from, effective_to = $to WHERE id = ?",
            )
            st.setObject(1, revisionId)
            assertThat(st.executeUpdate()).isEqualTo(1)
            st.close()
            c.createStatement().use { it.execute("SET session_replication_role = origin") }
        }
    }

    @Test
    @TestSecurity(user = "catalog-reader", roles = ["CATALOG_SCOPE_READ"])
    fun `a read-only principal cannot run the preview`() {
        Given { this } When {
            post("/api/v2/offerings/${UUID.randomUUID()}/revisions/${UUID.randomUUID()}/publish-simulation")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity
    fun `an anonymous caller cannot read evidence`() {
        Given { this } When {
            get("/api/v2/offerings/${UUID.randomUUID()}/revisions/${UUID.randomUUID()}/simulation-evidence")
        } Then {
            statusCode(401)
        }
    }

    /** Runs a suspend repository call on a duplicated Vert.x context, as a request would, and returns its conflict. */
    private fun conflictOf(block: suspend () -> Any?): CatalogConflictException {
        val failure = runCatching {
            VertxContextSupport.subscribeAndAwait {
                val context = Vertx.currentContext()
                val onContext = object : CoroutineDispatcher() {
                    override fun dispatch(coroutineContext: CoroutineContext, block: Runnable) {
                        context.runOnContext { block.run() }
                    }
                }
                Uni.createFrom().emitter<Any?> { emitter ->
                    CoroutineScope(onContext).launch {
                        runCatching { block() }.fold(emitter::complete, emitter::fail)
                    }
                }
            }
        }.exceptionOrNull()
        return generateSequence(failure) { it.cause }.filterIsInstance<CatalogConflictException>().firstOrNull()
            ?: throw AssertionError("expected a CatalogConflictException, got $failure", failure)
    }

    private fun lockVersion(revisionId: UUID): Long = dataSource.connection.use { c ->
        c.prepareStatement("SELECT lock_version FROM catalog_revisions WHERE id = ?").use { st ->
            st.setObject(1, revisionId)
            st.executeQuery().use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }
    }

    private fun assertStaleReviewRefused(offeringId: UUID, draftId: UUID, acknowledgement: String) {
        val original = catalog.beforePublishTransaction
        catalog.beforePublishTransaction = { error("a stale review must never reach the signing path") }
        try {
            val wrongReview = "0".repeat(64)
            publishIr(offeringId, draftId, bindReview(acknowledgement, wrongReview)) Then {
                statusCode(409)
                body("code", equalTo("PRODUCT_SIMULATION_STALE"))
            }
        } finally {
            catalog.beforePublishTransaction = original
        }
        assertDraftWithoutEvidence(offeringId, draftId)
    }

    private fun previewReview(offeringId: UUID, revisionId: UUID): String = Given { this } When {
        post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish-simulation")
    } Then {
        statusCode(200)
    } Extract {
        path<String>("reviewSha256")
    }

    private fun bindReview(body: String, reviewSha256: String): String =
        body.dropLast(1) + ""","simulationReviewSha256":"$reviewSha256"}"""

    private fun reviewedBody(reason: String, acknowledgement: String, reviewSha256: String): String =
        bindReview("""{"reason":"$reason","simulationAcknowledgement":{"reason":"$acknowledgement"}}""", reviewSha256)

    private fun publishReview(offeringId: UUID, revisionId: UUID, reason: String, acknowledgement: String) =
        publishIr(offeringId, revisionId, reviewedBody(reason, acknowledgement, previewReview(offeringId, revisionId)))

    private fun publishIr(offeringId: UUID, revisionId: UUID, body: String) = Given {
        contentType("application/json")
        body(body)
        header("If-Match", "\"0\"")
    } When {
        post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish-ir")
    }

    private fun assertDraftWithoutEvidence(offeringId: UUID, revisionId: UUID) {
        Given { this } When { get("/api/v2/revisions/$revisionId") } Then {
            statusCode(200)
            body("state", equalTo("DRAFT"))
        }
        Given { this } When {
            get("/api/v2/offerings/$offeringId/revisions/$revisionId/simulation-evidence")
        } Then {
            statusCode(404)
        }
    }

    private fun acknowledgedBy(revisionId: UUID): String? = dataSource.connection.use { c ->
        val st = c.prepareStatement(
            "SELECT acknowledged_by FROM catalog_publish_simulation_evidence WHERE revision_id = ?",
        )
        st.setObject(1, revisionId)
        val rs = st.executeQuery()
        (if (rs.next()) rs.getString(1) else null).also { st.close() }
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
            body("""{"reason":"first publication"}""")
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
                body("""{"code":"SAV_GT_$suffix","schemaRef":{"id":"org.openbank.banking.deposit","version":2}}""")
            } When {
                post("/api/v2/specifications")
            } Then {
                statusCode(201)
            } Extract { jsonPath().getString("id") },
        )
        val offeringId = UUID.fromString(
            Given {
                contentType("application/json")
                body("""{"specificationId":"$specificationId","code":"SAV_GT_${suffix}_CZ","market":$MARKET}""")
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
                        """"name":{"en":"Savings gate"},"attributes":$DEPOSIT_ATTRIBUTES""" +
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
