// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.infrastructure.catalog.CatalogJson
import com.openbank.productcatalog.infrastructure.catalog.CatalogSchemaProfile
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.greaterThanOrEqualTo
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
@TestSecurity(user = "test-operator", roles = ["ROLE_OPERATOR"])
@Suppress("LargeClass")
class CatalogPlatformResourceTest {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var mapper: ObjectMapper

    @Inject
    lateinit var catalogJson: CatalogJson

    @Test
    fun validatesTrustedIndustryPacks() {
        Given { this } When {
            get("/api/v2/product-types")
        } Then {
            statusCode(200)
            header("X-API-Version", equalTo("v2"))
            body("size()", greaterThanOrEqualTo(3))
        }

        validateInsurance(INSURANCE_ATTRIBUTES, expectedValid = true, schemaVersion = 2)
        validateInsurance(
            INSURANCE_ATTRIBUTES.dropLast(1) + ",\"cardConfig\":{}}",
            expectedValid = false,
            schemaVersion = 2,
        )
        validateInsurance(
            """{"coverage":{"amount":"100000.00","currency":"EUR"},"termYears":20,"premiumModel":"FIXED","perils":[],"exclusions":[],"limits":[],"deductibles":[],"underwritingQuestions":[]}""",
            expectedValid = false,
            schemaVersion = 2,
        )

        validateDeposit(
            """{"currency":"CZK","productType":"SAVINGS","interest":{"rateType":"FIXED","dayCount":"ACT_365","payoutFrequency":"MONTHLY","annualRate":"0.0425"}}""",
            expectedValid = true,
        )
        validateDeposit(
            """{"currency":"CZK","productType":"SAVINGS","interest":{"rateType":"TIERED","dayCount":"ACT_365","payoutFrequency":"MONTHLY","tiers":[{"fromBalance":"0","toBalance":"100000","annualRate":"0.03"},{"fromBalance":"100000","annualRate":"0.04"}]}}""",
            expectedValid = true,
        )
        validateDeposit(
            """{"currency":"CZK","productType":"SAVINGS","interest":{"rateType":"TIERED","dayCount":"ACT_365","payoutFrequency":"MONTHLY"}}""",
            expectedValid = false,
        )
    }

    @Test
    fun publishesADeclarativeDepositInterestProfile() {
        val specificationId = createDepositSpecification("SAVINGS_DECLARATIVE_E2E")
        val offeringId = createOffering(specificationId, "SAVINGS_DECLARATIVE_E2E_CZ")
        val revisionId = createDepositRevision(offeringId)
        setMaker(revisionId, "independent-deposit-author")

        Given {
            contentType("application/json")
            body("""{"reason":"approved declarative savings profile"}""")
            header("If-Match", "\"0\"")
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish")
        } Then {
            statusCode(200)
            body("state", equalTo("PUBLISHED"))
            body("content.attributes.interest.rateType", equalTo("FIXED"))
            body("content.attributes.interest.annualRate", equalTo("0.0425"))
        }

        Given { this } When {
            get("/api/v2/products/$offeringId")
        } Then {
            statusCode(200)
            body("state", equalTo("PUBLISHED"))
            body("content.attributes.interest.dayCount", equalTo("ACT_365"))
            body("marketCountries", equalTo(listOf("CZ")))
        }

        Given { this } When {
            get("/api/v2/revisions/$revisionId")
        } Then {
            statusCode(200)
            header("ETag", equalTo("\"1\""))
            body("id", equalTo(revisionId.toString()))
            body("offeringId", equalTo(offeringId.toString()))
            body("state", equalTo("PUBLISHED"))
            body("content.attributes.interest.annualRate", equalTo("0.0425"))
        }
    }

    @Test
    fun aDepositAuthoredThroughTheApiIsReadableByAccountServiceOncePublished() {
        val productId = createDepositSpecification("STUDIO_SAVER_E2E", schemaVersion = 3)
        val offeringId = createOffering(productId, "STUDIO_SAVER_E2E")
        val revisionId = createDepositRevision(offeringId, 3, withV3Classes(DEPOSIT_ATTRIBUTES), MIDNIGHT)
        assertAccountReads(productId, 404)

        setMaker(revisionId, "independent-deposit-author")
        publish(offeringId, revisionId)

        assertAccountReads(productId, 200)
        Given { this } When {
            get("/api/v1/products/$productId")
        } Then {
            body("id", equalTo(productId.toString()))
            body("code", equalTo("STUDIO_SAVER_E2E"))
            body("type", equalTo("SAVINGS"))
            body("currency", equalTo("CZK"))
            body("baseRate", equalTo(0.0425f))
        }
        Given { this } When {
            get("/api/v2/legacy-products/$productId/published-revision")
        } Then {
            body("id", equalTo(revisionId.toString()))
        }
    }

    @Test
    fun aPublishedDepositThatAccountsCannotHoldStaysUnreadableByAccountService() {
        fun published(code: String, schemaVersion: Int = 3, attributes: String): UUID {
            val productId = createDepositSpecification(code, schemaVersion)
            val offeringId = createOffering(productId, code)
            val revisionId = createDepositRevision(offeringId, schemaVersion, attributes, MIDNIGHT)
            setMaker(revisionId, "independent-deposit-author")
            publish(offeringId, revisionId)
            return productId
        }

        assertAccountReads(published("STUDIO_TIERED_E2E", attributes = withV3Classes(TIERED_DEPOSIT_ATTRIBUTES)), 404)
        assertAccountReads(published("STUDIO_OLDER_E2E", schemaVersion = 2, attributes = DEPOSIT_ATTRIBUTES), 404)
    }

    @Test
    fun aDepositThatWouldNotEarnItsInterestCannotBePublished() {
        val attributes = withV3Classes(DEPOSIT_ATTRIBUTES)
        fun refused(code: String, effectiveFrom: String?, effectiveTo: String?, reason: String, offer: String = code) {
            val productId = createDepositSpecification(code, schemaVersion = 3)
            val offering = createOffering(productId, offer)
            val revisionId = createDepositRevision(offering, 3, attributes, effectiveFrom, effectiveTo)
            setMaker(revisionId, "independent-deposit-author")
            Given {
                contentType("application/json")
                body("""{"reason":"approve a deposit"}""")
                header("If-Match", "\"0\"")
            } When {
                post("/api/v2/offerings/$offering/revisions/$revisionId/publish")
            } Then {
                statusCode(422)
                body("violations.size()", equalTo(1))
                body("violations[0].message", containsString(reason))
            }
            assertAccountReads(productId, 404)
        }

        refused("STUDIO_NO_START", null, null, "effectiveFrom must be set to midnight UTC")
        refused("STUDIO_AFTERNOON", "2026-01-01T14:07:00Z", null, "effectiveFrom must be set to midnight UTC")
        refused("STUDIO_ODD_END", MIDNIGHT, "2099-01-01T14:07:00Z", "effectiveTo must be midnight UTC")
        refused("STUDIO_TWO_OFFERS", MIDNIGHT, null, "must have the code of its specification", "STUDIO_PROMO")
    }

    @Test
    fun theFeesOfADepositAreReadableWhereTheCustomerChannelReadsThem() {
        fun fee(role: String) = """[{"code":"MAINT_FEE","kind":"AMOUNT","value":"49.00","currency":"CZK",""" +
            """"unit":"account","cadence":"MONTHLY"$role},{"code":"MIN_BALANCE","kind":"AMOUNT","value":"100.00",""" +
            """"currency":"CZK","unit":"account","cadence":"ONCE","role":"THRESHOLD"}]"""
        val attributes = withV3Classes(DEPOSIT_ATTRIBUTES)
        val refusedOffering = createOffering(createDepositSpecification("STUDIO_NO_ROLE", 3), "STUDIO_NO_ROLE")
        val unclassified = createDepositRevision(refusedOffering, 3, attributes, MIDNIGHT, prices = fee(""))
        setMaker(unclassified, "independent-deposit-author")
        Given {
            contentType("application/json")
            body("""{"reason":"approve a deposit"}""")
            header("If-Match", "\"0\"")
        } When {
            post("/api/v2/offerings/$refusedOffering/revisions/$unclassified/publish")
        } Then {
            statusCode(422)
            body("violations[0].instancePath", equalTo("/prices/0/role"))
        }

        val productId = createDepositSpecification("STUDIO_FEE_E2E", schemaVersion = 3)
        val offeringId = createOffering(productId, "STUDIO_FEE_E2E")
        val revisionId = createDepositRevision(offeringId, 3, attributes, MIDNIGHT, prices = fee(""","role":"FEE""""))
        setMaker(revisionId, "independent-deposit-author")
        publish(offeringId, revisionId)

        Given { this } When {
            get("/api/v1/products/$productId/fees")
        } Then {
            statusCode(200)
            body("size()", equalTo(1))
            body("[0].id", equalTo("MAINT_FEE"))
            body("[0].name", equalTo("Maint fee"))
            body("[0].amount", equalTo(49.0f))
            body("[0].currency", equalTo("CZK"))
            body("[0].frequency", equalTo("MONTHLY"))
        }
        Given { this } When { get("/api/v1/products/${UUID.randomUUID()}/fees") } Then { statusCode(404) }
    }

    private fun withV3Classes(attributes: String): String = attributes.dropLast(1) +
        ""","accountingClass":"CUSTOMER_DEPOSIT_SAVINGS",""" +
        """"regulatoryClass":{"finrepInstrument":"DEPOSITS_OVERNIGHT","counterpartySector":"HOUSEHOLDS"}}"""

    private fun quoted(value: String?): String = value?.let { "\"$it\"" } ?: "null"

    private fun assertAccountReads(productId: UUID, expectedStatus: Int) {
        listOf("/api/v1/products/$productId", "/api/v2/legacy-products/$productId/published-revision").forEach { path ->
            Given { this } When { get(path) } Then { statusCode(expectedStatus) }
        }
    }

    @Test
    fun publishesWithFourEyesAtomicallyAndExactly() {
        val specificationId = createSpecification("INS_TERM_LIFE_E2E")
        val offeringId = createOffering(specificationId, "INS_TERM_LIFE_E2E_CZ")
        val targetOfferingId = createOffering(specificationId, "INS_TERM_LIFE_TARGET_CZ")
        val revisionId = createRevision(offeringId, "Reference term life")
        insertDraftRelationship(revisionId, targetOfferingId)
        val relocationDraftId = createRevision(targetOfferingId, "Relocation target")
        val publishPath = "/api/v2/offerings/$offeringId/revisions/$revisionId/publish"

        Given {
            contentType("application/json")
            body("""{"reason":"self approval"}""")
            header("If-Match", "\"0\"")
        } When {
            post(publishPath)
        } Then {
            statusCode(403)
            body("code", equalTo("FOUR_EYES_REQUIRED"))
        }

        setMaker(revisionId, "independent-maker")
        assertPublishPreconditions(publishPath)
        val beforePublication = Instant.now().minusSeconds(1)
        publishAndAssertProjection(publishPath, offeringId, beforePublication)

        Given {
            contentType("application/json")
            body(revisionPayload("Changed after publication"))
            header("If-Match", "\"1\"")
        } When {
            put("/api/v2/offerings/$offeringId/revisions/$revisionId")
        } Then {
            statusCode(409)
            body("code", equalTo("CATALOG_CONFLICT"))
        }

        assertThat(decimalPrice(revisionId)).isEqualByComparingTo(BigDecimal(EXACT_PRICE))
        assertThat(rowCount("catalog_approvals", revisionId)).isEqualTo(1)
        assertThat(rowCount("catalog_audit", revisionId)).isEqualTo(2)
        assertThat(rowCount("catalog_outbox", revisionId)).isEqualTo(2)
        assertThat(validEventEnvelopeCount(revisionId)).isEqualTo(2)
        assertEventCursorAdvancesWithoutDuplicates()
        assertPublishedSnapshotIsDatabaseImmutable(revisionId, targetOfferingId, relocationDraftId)
    }

    @Test
    fun rejectsOversizedDeepAndOutOfRangeRevisionInputsBeforePersistence() {
        val specificationId = createSpecification("INS_TERM_LIFE_LIMITS")
        val offeringId = createOffering(specificationId, "INS_TERM_LIFE_LIMITS_CZ")
        val endpoint = "/api/v2/offerings/$offeringId/revisions"

        val deep = mapper.readTree(revisionPayload("Deep input")) as ObjectNode
        var nested = deep.withObject("attributes")
        repeat(CatalogSchemaProfile.MAX_NESTING_DEPTH + 1) { nested = nested.putObject("level") }
        given().contentType("application/json").body(mapper.writeValueAsString(deep)).post(endpoint).then()
            .statusCode(400)

        val oversized = mapper.readTree(revisionPayload("Large input")) as ObjectNode
        oversized.withObject("attributes").put("blob", "x".repeat(CatalogSchemaProfile.MAX_INSTANCE_BYTES + 1))
        given().contentType("application/json").body(mapper.writeValueAsString(oversized)).post(endpoint).then()
            .statusCode(400)

        val excessiveDecimal = mapper.readTree(revisionPayload("Decimal overflow")) as ObjectNode
        (excessiveDecimal.withArray("prices")[0] as ObjectNode).put("value", "100000000000000000000.00")
        given().contentType("application/json").body(mapper.writeValueAsString(excessiveDecimal)).post(endpoint).then()
            .statusCode(400)

        assertThat(aggregateCount("catalog_revisions", "offering_id", offeringId)).isZero()
    }

    @Test
    fun advancesSchemaVersionOnlyOnANewPinnedRevision() {
        installInsuranceSchemaVersion(2)
        val specificationId = createSpecification("INS_TERM_LIFE_SCHEMA_ADVANCE", schemaVersion = 1)
        val offeringId = createOffering(specificationId, "INS_TERM_LIFE_SCHEMA_ADVANCE_CZ")
        val first = createRevision(offeringId, "Schema version one", schemaVersion = 1)

        val mismatchedUpdate = mapper.readTree(revisionPayload("Wrong in-place schema", schemaVersion = 2))
        given().contentType("application/json").header("If-Match", "\"0\"")
            .body(mapper.writeValueAsString(mismatchedUpdate))
            .put("/api/v2/offerings/$offeringId/revisions/$first").then()
            .statusCode(400)

        setMaker(first, "independent-maker")
        publish(offeringId, first)
        val second = createRevision(offeringId, "Schema version two", schemaVersion = 2)

        given().get("/api/v2/offerings/$offeringId/revisions/$first").then()
            .statusCode(200)
            .body("schemaRef.version", equalTo(1))
        given().get("/api/v2/offerings/$offeringId/revisions/$second").then()
            .statusCode(200)
            .body("schemaRef.version", equalTo(2))
    }

    @Test
    fun refusesASecondOpenDraftForOneOffering() {
        val specificationId = createSpecification("INS_TERM_LIFE_SINGLE_DRAFT")
        val offeringId = createOffering(specificationId, "INS_TERM_LIFE_SINGLE_DRAFT_CZ")
        val first = createRevision(offeringId, "Only open draft")

        Given {
            contentType("application/json")
            body(revisionPayload("Double-submitted draft"))
        } When {
            post("/api/v2/offerings/$offeringId/revisions")
        } Then {
            statusCode(409)
            body("code", equalTo("CATALOG_CONFLICT"))
        }
        assertThat(aggregateCount("catalog_revisions", "offering_id", offeringId)).isEqualTo(1)

        setMaker(first, "independent-maker")
        publish(offeringId, first)
        createRevision(offeringId, "Next draft after publication")
    }

    @Test
    fun listsProductStudioAggregatesWithoutCrossOfferingRevisionLeakage() {
        val specificationId = createSpecification("INS_PRODUCT_STUDIO_LIST")
        val firstOfferingId = createOffering(specificationId, "INS_PRODUCT_STUDIO_LIST_CZ")
        val secondOfferingId = createOffering(specificationId, "INS_PRODUCT_STUDIO_LIST_DE")
        val firstRevisionId = createRevision(firstOfferingId, "Czech draft")
        createRevision(secondOfferingId, "German draft")

        val specificationIds = given().get("/api/v2/specifications").then().statusCode(200)
            .extract().jsonPath().getList("id", String::class.java)
        val offeringIds = given().get("/api/v2/offerings").then().statusCode(200)
            .extract().jsonPath().getList("id", String::class.java)
        val revisionIds = given().get("/api/v2/offerings/$firstOfferingId/revisions").then()
            .statusCode(200).extract().jsonPath().getList("id", String::class.java)

        assertThat(specificationIds).contains(specificationId.toString())
        assertThat(offeringIds).contains(firstOfferingId.toString(), secondOfferingId.toString())
        assertThat(revisionIds).containsExactly(firstRevisionId.toString())
    }

    @Test
    fun publishesOnlyBundlesWithPublishedNonCyclicComponents() {
        val specificationId = createSpecification("INS_BUNDLE_E2E")
        val componentOfferingId = createOffering(specificationId, "INS_BUNDLE_COMPONENT")
        val componentRevisionId = createRevision(componentOfferingId, "Bundle component")
        setMaker(componentRevisionId, "component-author")
        publish(componentOfferingId, componentRevisionId)

        val bundleOfferingId = createOffering(specificationId, "INS_BUNDLE_STARTER")
        val bundleRevisionId = createRevision(
            bundleOfferingId,
            "Starter bundle",
            "[{\"kind\":\"BUNDLE\",\"targetOfferingId\":\"$componentOfferingId\"}]",
        )
        setMaker(bundleRevisionId, "bundle-author")
        publish(bundleOfferingId, bundleRevisionId)

        assertSelfRelationshipIsRejected(bundleOfferingId)
        assertUnpublishedBundleComponentIsRejected(specificationId)
        assertBroaderBundleAudienceIsRejected(specificationId)
    }

    @Test
    fun acceptsOutboxWritesFromThePreviousV2BinaryDuringRollingDeployment() {
        val eventId = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO catalog_outbox " +
                    "(id, aggregate_type, aggregate_id, event_type, schema_version, occurred_at, payload) " +
                    "VALUES (?, 'REVISION', ?, 'test.previous_v2_writer', 1, now(), CAST(? AS jsonb))",
            ).use { statement ->
                statement.setObject(1, eventId)
                statement.setObject(2, UUID.randomUUID())
                statement.setString(3, "{\"source\":\"previous-v2-binary\"}")
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
        }
        assertThat(previousWriterEventCount(eventId)).isEqualTo(1)
    }

    @Test
    fun serializesDraftChildInsertionBeforeConcurrentPublication() {
        val specificationId = createSpecification("INS_CHILD_PUBLISH_SERIALIZATION")
        val offeringId = createOffering(specificationId, "INS_CHILD_PUBLISH_SERIALIZATION_CZ")
        val revisionId = createRevision(offeringId, "Concurrent child lock")
        val childInserted = CountDownLatch(1)
        val releaseChildTransaction = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val childCommit = executor.submit(
                Callable {
                    dataSource.connection.use { connection ->
                        connection.autoCommit = false
                        connection.prepareStatement(
                            "INSERT INTO catalog_price_components " +
                                "(id, revision_id, code, kind, value, unit, cadence, tax_treatment) " +
                                "VALUES (?, ?, 'CONCURRENT', 'RATE', 1, 'annual-rate', 'ANNUALLY', 'UNSPECIFIED')",
                        ).use { statement ->
                            statement.setObject(1, UUID.randomUUID())
                            statement.setObject(2, revisionId)
                            assertThat(statement.executeUpdate()).isEqualTo(1)
                        }
                        childInserted.countDown()
                        check(releaseChildTransaction.await(5, TimeUnit.SECONDS))
                        connection.commit()
                    }
                    true
                },
            )
            check(childInserted.await(5, TimeUnit.SECONDS))
            val publication = executor.submit(
                Callable {
                    dataSource.connection.use { connection ->
                        connection.prepareStatement(
                            "UPDATE catalog_revisions SET state = 'PUBLISHED', effective_from = now(), " +
                                "checker_id = 'concurrent-checker', reason = 'concurrency proof', " +
                                "content_hash = repeat('c', 64) WHERE id = ?",
                        ).use { statement ->
                            statement.setObject(1, revisionId)
                            statement.executeUpdate()
                        }
                    }
                },
            )

            assertThatThrownBy { publication.get(250, TimeUnit.MILLISECONDS) }
                .isInstanceOf(TimeoutException::class.java)
            releaseChildTransaction.countDown()
            assertThat(childCommit.get(5, TimeUnit.SECONDS)).isTrue()
            assertThat(publication.get(5, TimeUnit.SECONDS)).isEqualTo(1)
        } finally {
            releaseChildTransaction.countDown()
            executor.shutdownNow()
        }
    }

    private fun publishAndAssertProjection(publishPath: String, offeringId: UUID, beforePublication: Instant) {
        Given {
            contentType("application/json")
            body("""{"reason":"approved product launch"}""")
            header("If-Match", "\"0\"")
        } When {
            post(publishPath)
        } Then {
            statusCode(200)
            header("ETag", equalTo("\"1\""))
            body("state", equalTo("PUBLISHED"))
            body("checkerId", equalTo("test-operator"))
        }

        Given { this } When {
            get("/api/v2/products/$offeringId?effectiveAt=$beforePublication")
        } Then {
            statusCode(404)
        }

        Given { this } When {
            get("/api/v2/products/$offeringId")
        } Then {
            statusCode(200)
            body("state", equalTo("PUBLISHED"))
            body("content.attributes.currency", nullValue())
            body("content.attributes.coverage.currency", equalTo("EUR"))
            body("content.attributes.premium.amount", equalTo("12.3400"))
            body("content.prices[0].value", equalTo(EXACT_PRICE))
        }
    }

    @Test
    fun priceComponentRoleIsClosedOptionalAndRoundTrips() {
        // #13230: a component may say what it is; absent means "authored before roles" and stays absent.
        val offeringId = createOffering(createSpecification("INS_TERM_LIFE_ROLE"), "INS_TERM_LIFE_ROLE_CZ")
        val withRole = revisionPayload(
            "Roled",
        ).replace(""""taxTreatment":"EXEMPT"""", """"taxTreatment":"EXEMPT","role":"LIMIT"""")
        val roledId = Given {
            contentType("application/json")
            body(withRole)
        } When { post("/api/v2/offerings/$offeringId/revisions") } Then {
            statusCode(201)
            body("content.prices[0].role", equalTo("LIMIT"))
        } Extract { path<String>("id") }
        Given { this } When { get("/api/v2/revisions/$roledId") } Then {
            statusCode(200)
            body("content.prices[0].role", equalTo("LIMIT"))
        }
        val legacyOffering = createOffering(createSpecification("INS_TERM_LIFE_NOROLE"), "INS_TERM_LIFE_NOROLE_CZ")
        val plainId = createRevision(legacyOffering, "No role")
        Given { this } When { get("/api/v2/revisions/$plainId") } Then {
            statusCode(200)
            body("content.prices[0].role", nullValue())
        }
        val unknown = revisionPayload(
            "Bad role",
        ).replace(""""taxTreatment":"EXEMPT"""", """"taxTreatment":"EXEMPT","role":"BONUS"""")
        Given {
            contentType("application/json")
            body(unknown)
        } When { post("/api/v2/offerings/$offeringId/revisions") } Then { statusCode(400) }
    }

    @Test
    fun onlyOneConcurrentDraftUpdateWins() {
        val specificationId = createSpecification("INS_TERM_LIFE_RACE")
        val offeringId = createOffering(specificationId, "INS_TERM_LIFE_RACE_CZ")
        val revisionId = createRevision(offeringId, "Before concurrent update")
        val path = "/api/v2/offerings/$offeringId/revisions/$revisionId"
        val auditsBefore = actionCount("catalog_audit", "REVISION_UPDATED")
        val eventsBefore = eventCount("com.openbank.catalog.revision_updated")
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        val results = try {
            executor.invokeAll(
                listOf("Concurrent A", "Concurrent B").map { name ->
                    Callable {
                        check(start.await(5, TimeUnit.SECONDS))
                        given()
                            .contentType("application/json")
                            .body(revisionPayload(name))
                            .header("If-Match", "\"0\"")
                            .put(path)
                            .statusCode
                    }
                }.also { start.countDown() },
            ).map { it.get(15, TimeUnit.SECONDS) }.sorted()
        } finally {
            executor.shutdownNow()
        }

        assertThat(results).containsExactly(200, 412)
        assertThat(actionCount("catalog_audit", "REVISION_UPDATED") - auditsBefore).isEqualTo(1)
        assertThat(eventCount("com.openbank.catalog.revision_updated") - eventsBefore).isEqualTo(1)
    }

    @Test
    fun lastContentEditorBecomesMakerAndCannotSelfPublish() {
        val specificationId = createSpecification("INS_TERM_LIFE_EDITOR")
        val offeringId = createOffering(specificationId, "INS_TERM_LIFE_EDITOR_CZ")
        val revisionId = createRevision(offeringId, "Initial author")
        setMaker(revisionId, "original-maker")

        Given {
            contentType("application/json")
            body(revisionPayload("Changed by test operator"))
            header("If-Match", "\"0\"")
        } When {
            put("/api/v2/offerings/$offeringId/revisions/$revisionId")
        } Then {
            statusCode(200)
            body("makerId", equalTo("test-operator"))
        }

        Given {
            contentType("application/json")
            body("""{"reason":"attempt to approve own edit"}""")
            header("If-Match", "\"1\"")
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish")
        } Then {
            statusCode(403)
            body("code", equalTo("FOUR_EYES_REQUIRED"))
        }
    }

    @Test
    @TestSecurity(user = OUTBOX_FAILURE_ACTOR, roles = ["ROLE_OPERATOR"])
    fun rollsBackDomainAuditAndOutboxTogether() {
        val specificationId = createSpecification("INS_TERM_LIFE_ROLLBACK")
        val offeringId = createOffering(specificationId, "INS_TERM_LIFE_ROLLBACK_CZ")
        val draftsBefore = aggregateCount("catalog_revisions", "offering_id", offeringId)
        val auditBefore = actionCount("catalog_audit", "REVISION_DRAFTED")
        val outboxBefore = eventCount("com.openbank.catalog.revision_drafted")

        installFailingOutboxTrigger()
        try {
            Given {
                contentType("application/json")
                body(revisionPayload("Must roll back"))
            } When {
                post("/api/v2/offerings/$offeringId/revisions")
            } Then {
                statusCode(500)
            }
        } finally {
            removeFailingOutboxTrigger()
        }

        assertThat(aggregateCount("catalog_revisions", "offering_id", offeringId)).isEqualTo(draftsBefore)
        assertThat(actionCount("catalog_audit", "REVISION_DRAFTED")).isEqualTo(auditBefore)
        assertThat(eventCount("com.openbank.catalog.revision_drafted")).isEqualTo(outboxBefore)
    }

    private fun assertPublishPreconditions(publishPath: String) {
        Given {
            contentType("application/json")
            body("""{"reason":"approved product launch"}""")
        } When {
            post(publishPath)
        } Then {
            statusCode(428)
            body("code", equalTo("PRECONDITION_REQUIRED"))
        }

        Given {
            contentType("application/json")
            body("""{"reason":"approved product launch"}""")
            header("If-Match", "\"9\"")
        } When {
            post(publishPath)
        } Then {
            statusCode(412)
            body("code", equalTo("PRECONDITION_FAILED"))
        }
    }

    private fun validateInsurance(attributes: String, expectedValid: Boolean, schemaVersion: Int) {
        Given {
            contentType("application/json")
            body("""{"attributes":$attributes}""")
        } When {
            post("/api/v2/product-types/org.openbank.insurance.term-life/versions/$schemaVersion/validate")
        } Then {
            statusCode(200)
            body("valid", equalTo(expectedValid))
        }
    }

    private fun validateDeposit(attributes: String, expectedValid: Boolean) {
        Given {
            contentType("application/json")
            body("""{"attributes":$attributes}""")
        } When {
            post("/api/v2/product-types/org.openbank.banking.deposit/versions/2/validate")
        } Then {
            statusCode(200)
            body("valid", equalTo(expectedValid))
        }
    }

    private fun createSpecification(code: String, schemaVersion: Int = 2): UUID = UUID.fromString(
        (
            Given {
                contentType("application/json")
                body(
                    """{"code":"$code","schemaRef":{"id":"org.openbank.insurance.term-life","version":$schemaVersion}}""",
                )
            } When {
                post("/api/v2/specifications")
            } Then {
                statusCode(201)
                header("ETag", equalTo("\"0\""))
            }
            ).extract().jsonPath().getString("id"),
    )

    private fun createDepositSpecification(code: String, schemaVersion: Int = 2): UUID = UUID.fromString(
        (
            Given {
                contentType("application/json")
                body("""{"code":"$code","schemaRef":{"id":"org.openbank.banking.deposit","version":$schemaVersion}}""")
            } When {
                post("/api/v2/specifications")
            } Then {
                statusCode(201)
                header("ETag", equalTo("\"0\""))
            }
            ).extract().jsonPath().getString("id"),
    )

    private fun createOffering(specificationId: UUID, code: String, market: String = DEFAULT_MARKET): UUID =
        UUID.fromString(
            (
                Given {
                    contentType("application/json")
                    body(
                        """{"specificationId":"$specificationId","code":"$code","market":$market}""",
                    )
                } When {
                    post("/api/v2/offerings")
                } Then {
                    statusCode(201)
                    header("ETag", equalTo("\"0\""))
                }
                ).extract().jsonPath().getString("id"),
        )

    private fun createRevision(
        offeringId: UUID,
        name: String,
        relationships: String = "[]",
        schemaVersion: Int = 2,
    ): UUID = UUID.fromString(
        (
            Given {
                contentType("application/json")
                body(revisionPayload(name, relationships, schemaVersion))
            } When {
                post("/api/v2/offerings/$offeringId/revisions")
            } Then {
                statusCode(201)
                header("ETag", equalTo("\"0\""))
                body("state", equalTo("DRAFT"))
            }
            ).extract().jsonPath().getString("id"),
    )

    private fun createDepositRevision(
        offeringId: UUID,
        schemaVersion: Int = 2,
        attributes: String = DEPOSIT_ATTRIBUTES,
        effectiveFrom: String? = null,
        effectiveTo: String? = null,
        prices: String = "[]",
    ): UUID = UUID.fromString(
        (
            Given {
                contentType("application/json")
                body(
                    """{"schemaRef":{"id":"org.openbank.banking.deposit","version":$schemaVersion},""" +
                        """"name":{"en":"Declarative savings"},"attributes":$attributes,""" +
                        """"prices":$prices,""" +
                        """"effectiveFrom":${quoted(effectiveFrom)},"effectiveTo":${quoted(effectiveTo)}}""",
                )
            } When {
                post("/api/v2/offerings/$offeringId/revisions")
            } Then {
                statusCode(201)
                header("ETag", equalTo("\"0\""))
                body("state", equalTo("DRAFT"))
            }
            ).extract().jsonPath().getString("id"),
    )

    private fun revisionPayload(name: String, relationships: String = "[]", schemaVersion: Int = 2): String =
        """{"schemaRef":{"id":"org.openbank.insurance.term-life","version":$schemaVersion},""" +
            """"name":{"en":"$name"},"attributes":${attributesFor(schemaVersion)},"prices":[{""" +
            """"code":"PREMIUM","kind":"AMOUNT","value":"$EXACT_PRICE","currency":"EUR","unit":"policy",""" +
            """"cadence":"MONTHLY","taxTreatment":"EXEMPT"}],"relationships":$relationships}"""

    private fun publish(offeringId: UUID, revisionId: UUID) {
        Given {
            contentType("application/json")
            body("{\"reason\":\"independent bundle component approval\"}")
            header("If-Match", "\"0\"")
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish")
        } Then {
            statusCode(200)
            body("state", equalTo("PUBLISHED"))
        }
    }

    private fun assertSelfRelationshipIsRejected(bundleOfferingId: UUID) {
        Given {
            contentType("application/json")
            body(
                revisionPayload(
                    "Self relationship",
                    relationships = "[{\"kind\":\"BUNDLE\",\"targetOfferingId\":\"$bundleOfferingId\"}]",
                ),
            )
        } When {
            post("/api/v2/offerings/$bundleOfferingId/revisions")
        } Then {
            statusCode(400)
        }
    }

    private fun assertUnpublishedBundleComponentIsRejected(specificationId: UUID) {
        val unpublishedOfferingId = createOffering(specificationId, "INS_BUNDLE_UNPUBLISHED")
        createRevision(unpublishedOfferingId, "Unpublished component")
        val bundleOfferingId = createOffering(specificationId, "INS_BUNDLE_INVALID")
        val bundleRevisionId = createRevision(
            bundleOfferingId,
            "Invalid bundle",
            "[{\"kind\":\"BUNDLE\",\"targetOfferingId\":\"$unpublishedOfferingId\"}]",
        )
        setMaker(bundleRevisionId, "bundle-author")
        publishExpecting(bundleOfferingId, bundleRevisionId, 409)
    }

    private fun assertBroaderBundleAudienceIsRejected(specificationId: UUID) {
        val privateComponentOfferingId = createOffering(
            specificationId,
            "INS_BUNDLE_PRIVATE_COMPONENT",
            """{"countries":["CZ"],"channels":["WEB"],"segments":["employee"],"locales":["cs-CZ"]}""",
        )
        val privateComponentRevisionId = createRevision(privateComponentOfferingId, "Employee component")
        setMaker(privateComponentRevisionId, "private-component-author")
        publish(privateComponentOfferingId, privateComponentRevisionId)
        val broadBundleOfferingId = createOffering(specificationId, "INS_BUNDLE_BROAD")
        val broadBundleRevisionId = createRevision(
            broadBundleOfferingId,
            "Broad bundle",
            "[{\"kind\":\"BUNDLE\",\"targetOfferingId\":\"$privateComponentOfferingId\"}]",
        )
        setMaker(broadBundleRevisionId, "broad-bundle-author")
        publishExpecting(broadBundleOfferingId, broadBundleRevisionId, 400)
    }

    private fun publishExpecting(offeringId: UUID, revisionId: UUID, status: Int) {
        Given {
            contentType("application/json")
            body("{\"reason\":\"components are ready\"}")
            header("If-Match", "\"0\"")
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish")
        } Then {
            statusCode(status)
            if (status == 409) body("code", equalTo("CATALOG_CONFLICT"))
        }
    }

    private fun attributesFor(schemaVersion: Int): String =
        if (schemaVersion == 1) LEGACY_INSURANCE_ATTRIBUTES else INSURANCE_ATTRIBUTES

    private fun setMaker(revisionId: UUID, maker: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE catalog_revisions SET maker_id = ? WHERE id = ?").use { statement ->
                statement.setString(1, maker)
                statement.setObject(2, revisionId)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
        }
    }

    private fun decimalPrice(revisionId: UUID): BigDecimal = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT value FROM catalog_price_components WHERE revision_id = ? AND code = 'PREMIUM'",
        ).use { statement ->
            statement.setObject(1, revisionId)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getBigDecimal(1)
            }
        }
    }

    private fun insertDraftRelationship(revisionId: UUID, targetOfferingId: UUID) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO catalog_relationships (id, revision_id, target_offering_id, kind) " +
                    "VALUES (?, ?, ?, 'RELATED')",
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, revisionId)
                statement.setObject(3, targetOfferingId)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
        }
    }

    private fun assertPublishedSnapshotIsDatabaseImmutable(
        revisionId: UUID,
        targetOfferingId: UUID,
        relocationDraftId: UUID,
    ) {
        assertThatThrownBy {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "UPDATE catalog_revisions SET content = to_jsonb(CAST(? AS text)) WHERE id = ?",
                ).use { statement ->
                    statement.setString(1, "{\"tampered\":true}")
                    statement.setObject(2, revisionId)
                    statement.executeUpdate()
                }
            }
        }.hasMessageContaining("is immutable")

        assertImmutableChild(
            "INSERT INTO catalog_price_components " +
                "(id, revision_id, code, kind, value, unit, cadence, tax_treatment) " +
                "VALUES (?, ?, 'LATE_PRICE', 'RATE', 1, 'annual-rate', 'ANNUALLY', 'UNSPECIFIED')",
            revisionId,
        )
        assertImmutableChild(
            "UPDATE catalog_price_components SET value = 2 WHERE revision_id = ? AND code = 'PREMIUM'",
            revisionId,
            idFirst = true,
        )
        assertImmutableChild(
            "DELETE FROM catalog_price_components WHERE revision_id = ? AND code = 'PREMIUM'",
            revisionId,
            idFirst = true,
        )
        assertImmutableRelocation("catalog_price_components", revisionId, relocationDraftId)
        assertImmutableRelationshipInsert(revisionId, targetOfferingId)
        assertImmutableChild(
            "UPDATE catalog_relationships SET kind = 'REPLACEMENT' WHERE revision_id = ?",
            revisionId,
            idFirst = true,
        )
        assertImmutableChild(
            "DELETE FROM catalog_relationships WHERE revision_id = ?",
            revisionId,
            idFirst = true,
        )
        assertImmutableRelocation("catalog_relationships", revisionId, relocationDraftId)
    }

    private fun assertImmutableRelocation(table: String, revisionId: UUID, draftRevisionId: UUID) {
        assertThatThrownBy {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "UPDATE $table SET revision_id = ? WHERE revision_id = ?",
                ).use { statement ->
                    statement.setObject(1, draftRevisionId)
                    statement.setObject(2, revisionId)
                    statement.executeUpdate()
                }
            }
        }.hasMessageContaining("child is immutable")
    }

    private fun assertImmutableChild(sql: String, revisionId: UUID, idFirst: Boolean = false) {
        assertThatThrownBy {
            dataSource.connection.use { connection ->
                connection.prepareStatement(sql).use { statement ->
                    if (idFirst) {
                        statement.setObject(1, revisionId)
                    } else {
                        statement.setObject(1, UUID.randomUUID())
                        statement.setObject(2, revisionId)
                    }
                    statement.executeUpdate()
                }
            }
        }.hasMessageContaining("child is immutable")
    }

    private fun assertImmutableRelationshipInsert(revisionId: UUID, targetOfferingId: UUID) {
        assertThatThrownBy {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "INSERT INTO catalog_relationships (id, revision_id, target_offering_id, kind) " +
                        "VALUES (?, ?, ?, 'REPLACEMENT')",
                ).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, revisionId)
                    statement.setObject(3, targetOfferingId)
                    statement.executeUpdate()
                }
            }
        }.hasMessageContaining("child is immutable")
    }

    private fun assertEventCursorAdvancesWithoutDuplicates() {
        val firstPage = given().queryParam("limit", 1).get("/api/v2/events").then()
            .statusCode(200)
            .extract()
        val firstId = firstPage.jsonPath().getString("items[0].id")
        val cursor = firstPage.jsonPath().getString("nextCursor")
        assertThat(cursor).isNotBlank()

        val followingIds = given().queryParam("after", cursor).queryParam("limit", 500)
            .get("/api/v2/events").then().statusCode(200)
            .extract().jsonPath().getList("items.id", String::class.java)
        assertThat(followingIds).doesNotContain(firstId)
        given().queryParam("after", "not-a-cursor").get("/api/v2/events").then().statusCode(400)
    }

    private fun installInsuranceSchemaVersion(version: Int) {
        dataSource.connection.use { connection ->
            val document = connection.prepareStatement(
                "SELECT document FROM catalog_schemas " +
                    "WHERE schema_id = 'org.openbank.insurance.term-life' AND schema_version = 1",
            ).use { statement ->
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    (mapper.readTree(rows.getString(1)) as ObjectNode).also {
                        it.put("\$id", "urn:catalog-schema:org.openbank.insurance.term-life:$version")
                    }
                }
            }
            connection.prepareStatement(
                "INSERT INTO catalog_schemas " +
                    "(key, schema_id, schema_version, document, sha256, registered_at) " +
                    "VALUES (?, 'org.openbank.insurance.term-life', ?, CAST(? AS jsonb), ?, now()) " +
                    "ON CONFLICT DO NOTHING",
            ).use { statement ->
                statement.setString(1, "org.openbank.insurance.term-life:$version")
                statement.setInt(2, version)
                statement.setString(3, mapper.writeValueAsString(document))
                statement.setString(4, catalogJson.sha256(document))
                statement.executeUpdate()
            }
        }
    }

    private fun installFailingOutboxTrigger() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """CREATE FUNCTION fail_test_catalog_outbox() RETURNS TRIGGER AS 'BEGIN """ +
                        """RAISE EXCEPTION ''forced outbox failure''; END;' LANGUAGE plpgsql""",
                )
                statement.execute(
                    """CREATE TRIGGER trg_fail_test_catalog_outbox BEFORE INSERT ON catalog_outbox """ +
                        """FOR EACH ROW WHEN (NEW.event_type = 'com.openbank.catalog.revision_drafted' """ +
                        """AND NEW.payload ->> 'actorId' = '$OUTBOX_FAILURE_ACTOR') """ +
                        """EXECUTE FUNCTION fail_test_catalog_outbox()""",
                )
            }
        }
    }

    private fun removeFailingOutboxTrigger() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("DROP TRIGGER IF EXISTS trg_fail_test_catalog_outbox ON catalog_outbox")
                statement.execute("DROP FUNCTION IF EXISTS fail_test_catalog_outbox()")
            }
        }
    }

    private fun aggregateCount(table: String, idColumn: String, id: UUID): Long =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT COUNT(*) FROM $table WHERE $idColumn = ?").use { statement ->
                statement.setObject(1, id)
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    rows.getLong(1)
                }
            }
        }

    private fun actionCount(table: String, action: String): Long = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT COUNT(*) FROM $table WHERE action = ?").use { statement ->
            statement.setString(1, action)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    private fun eventCount(eventType: String): Long = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT COUNT(*) FROM catalog_outbox WHERE event_type = ?").use { statement ->
            statement.setString(1, eventType)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    private fun previousWriterEventCount(eventId: UUID): Long = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT COUNT(*) FROM catalog_outbox " +
                "WHERE id = ? AND headers = '{}'::jsonb AND created_at IS NOT NULL",
        ).use { statement ->
            statement.setObject(1, eventId)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    private fun rowCount(table: String, aggregateId: UUID): Long = dataSource.connection.use { connection ->
        val idColumn = if (table == "catalog_approvals") "revision_id" else "aggregate_id"
        connection.prepareStatement("SELECT COUNT(*) FROM $table WHERE $idColumn = ?").use { statement ->
            statement.setObject(1, aggregateId)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    private fun validEventEnvelopeCount(aggregateId: UUID): Long = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """SELECT COUNT(*) FROM catalog_outbox WHERE aggregate_id = ? """ +
                """AND payload->>'eventId' = CAST(id AS text) """ +
                """AND payload->>'aggregateType' = aggregate_type """ +
                """AND payload->>'aggregateId' = CAST(aggregate_id AS text) """ +
                """AND payload->>'eventType' = event_type """ +
                """AND CAST(payload->>'schemaVersion' AS integer) = schema_version """ +
                """AND payload->>'occurredAt' IS NOT NULL AND payload->>'actorId' = 'test-operator'""",
        ).use { statement ->
            statement.setObject(1, aggregateId)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    private companion object {
        const val OUTBOX_FAILURE_ACTOR = "outbox-rollback-test-operator"
        const val EXACT_PRICE = "10000000000000000000.10"
        const val DEFAULT_MARKET = """{"countries":["CZ"],"channels":["WEB"],"locales":["cs-CZ"]}"""
        const val LEGACY_INSURANCE_ATTRIBUTES =
            """{"coverage":{"amount":"100000.00","currency":"EUR"},"termYears":20,"premiumModel":"CALCULATED"}"""
        const val INSURANCE_ATTRIBUTES =
            """{"coverage":{"amount":"100000.00","currency":"EUR"},"termYears":20,"smokerAccepted":true,"premiumModel":"FIXED","premium":{"amount":"12.3400","currency":"EUR","cadence":"MONTHLY"},"perils":[{"code":"DEATH","description":"Death during the insured term"}],"exclusions":[{"code":"FRAUD","description":"Fraud or deliberate misrepresentation"}],"limits":[{"kind":"PER_EVENT","amount":"100000.00","currency":"EUR"}],"deductibles":[{"kind":"PER_CLAIM","amount":"0","currency":"EUR"}],"underwritingQuestions":[{"id":"smoker","question":"Do you use tobacco?","answerType":"BOOLEAN","required":true}]}"""
        const val MIDNIGHT = "2026-01-01T00:00:00Z"
        const val TIERED_DEPOSIT_ATTRIBUTES =
            """{"currency":"CZK","productType":"SAVINGS","interest":{"rateType":"TIERED","dayCount":"ACT_365","payoutFrequency":"MONTHLY","tiers":[{"fromBalance":"0","annualRate":"0.03"}]}}"""
        const val DEPOSIT_ATTRIBUTES =
            """{"currency":"CZK","productType":"SAVINGS","interest":{"rateType":"FIXED","dayCount":"ACT_365","payoutFrequency":"MONTHLY","annualRate":"0.0425"}}"""
    }
}
