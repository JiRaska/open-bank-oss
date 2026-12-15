// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.infrastructure.catalog.CatalogJson
import com.openbank.productcatalog.infrastructure.security.CatalogScopeIdentityAugmentor
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * #18049: approvals given under the pre-fix digest form, which bound the draft's optimistic-lock version, must
 * survive a later draft write that leaves the approved content unchanged, and must still be invalidated by one
 * that changes it. The legacy approval is seeded over JDBC exactly as V24 records it, everything else is driven
 * through HTTP. Every draft here has no `effectiveFrom`, so publication also proves the frozen digest is the one
 * the approvals bound, not one recomputed after publication assigns the interval (the consumer equality
 * `approval.digest == revision.approvalDigest` that pension-service checks).
 */
@QuarkusTest
@TestProfile(LegacyApprovalDigestIT.ConformancePack::class)
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class LegacyApprovalDigestIT {
    class ConformancePack : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf(
            "openbank.catalog.packs" to "banking,conformance",
            "openbank.catalog.reference-offerings-enabled" to "false",
            "openbank.catalog.approval.authorities.WIDGET_SAFETY_APPROVER.scope" to "widget:safety-approve",
            "openbank.catalog.approval.authorities.WIDGET_SAFETY_APPROVER.realm-role" to "ROLE_WIDGET_SAFETY",
        )
    }

    @Inject
    lateinit var catalogJson: CatalogJson

    @Inject
    lateinit var mapper: ObjectMapper

    @Test
    @Order(1)
    @TestSecurity(user = "widget-maker", roles = ["ROLE_OPERATOR"])
    fun `maker drafts three ready widgets with no effective interval`() {
        kept = draft("WIDGET_LEGACY_KEPT")
        edited = draft("WIDGET_LEGACY_EDITED")
        current = draft("WIDGET_CURRENT")
        unrecorded = draft("WIDGET_LEGACY_UNRECORDED")
        split = draft("WIDGET_LEGACY_SPLIT")
    }

    @Test
    @Order(2)
    fun `legacy approvals are seeded at lock version 0, as V24 records them`() {
        keptDigest = seedLegacyApproval(kept)
        seedLegacyApproval(edited)
        // Given by a pre-#18049 pod during the rolling deployment, after V24 ran: no lock record.
        unrecordedDigest = seedLegacyApproval(unrecorded, recorded = false)
        seedLegacyApproval(split)
        assertThat(keptDigest).isNotEqualTo(digest(kept, legacy = false))
    }

    @Test
    @Order(3)
    @TestSecurity(user = "widget-maker", roles = ["ROLE_OPERATOR"])
    fun `maker writes both drafts again, one unchanged and one with new content`() {
        put(kept, WIDGET_NAME, "\"0\"")
        put(edited, "Widget, renamed", "\"0\"")
        put(unrecorded, WIDGET_NAME, "\"0\"")
        assertThat(digest(unrecorded, legacy = true)).isNotEqualTo(unrecordedDigest)
        assertThat(recordedLocks(unrecorded)).containsExactly(0L)
        // A pre-#18049 pod approves the split draft after that write: a second, unrecorded legacy approval at
        // lock 1, under a different digest than the recorded one at lock 0, which still verifies too.
        put(split, WIDGET_NAME, "\"0\"")
        seedLegacyApproval(split, recorded = false)
        // The pre-fix lookup recomputed the legacy form at the CURRENT lock version, and lost the approval.
        assertThat(digest(kept, legacy = true)).isNotEqualTo(keptDigest)
    }

    @Test
    @Order(4)
    @TestSecurity(
        user = "safety-officer",
        roles = ["ROLE_OPERATOR", "ROLE_WIDGET_SAFETY"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "widget:safety-approve catalog:read"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "iss", value = ISSUER),
            Claim(key = "sub", value = "safety-officer"),
        ],
    )
    fun `the unchanged draft keeps its legacy approval, the edited one loses it`() {
        val approvals = approvals(kept)
        assertThat(approvals.map { it.get("role").asText() }).containsExactly("SAFETY_OFFICER")
        assertThat(approvals.single().get("digest").asText()).isEqualTo(keptDigest)
        assertThat(approvals(edited)).isEmpty()
        // The draft write recorded the unrecorded approval's lock before moving it, so it survived too.
        assertThat(approvals(unrecorded).single().get("digest").asText()).isEqualTo(unrecordedDigest)
        approve(unrecorded, 409, "\"1\"")
        // Split: both approvals stay visible, and approving is refused rather than picking one binding.
        assertThat(approvals(split).map { it.get("digest").asText() }.distinct()).hasSize(2)
        approve(split, 409, "\"1\"", "split across 2 digest bindings")
        approve(kept, 409, "\"1\"") // the legacy approval still occupies its role
        approve(current, 201, "\"0\"")
        assertThat(approvals(current).single().get("digest").asText()).isEqualTo(digest(current, legacy = false))
    }

    @Test
    @Order(5)
    @TestSecurity(user = "widget-checker", roles = ["ROLE_OPERATOR"])
    fun `the edited draft cannot publish, the other two publish with a frozen digest`() {
        publish(edited, 409, "\"1\"")
        // Same for a publisher holding no approval authority.
        assertThat(publish(split, 409, "\"1\"").toString())
            .contains("split across 2 digest bindings").doesNotContain("SAFETY_OFFICER")
        keptFrozen = publish(kept, 200, "\"1\"").let { frozen(it) }
        unrecordedFrozen = publish(unrecorded, 200, "\"1\"").let { frozen(it) }
        currentFrozen = publish(current, 200, "\"0\"").let { frozen(it) }
    }

    @Test
    @Order(6)
    @TestSecurity(
        user = "safety-officer",
        roles = ["ROLE_OPERATOR", "ROLE_WIDGET_SAFETY"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "widget:safety-approve catalog:read"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "iss", value = ISSUER),
            Claim(key = "sub", value = "safety-officer"),
        ],
    )
    fun `the frozen digest is the one every approval bound, as the pension consumer checks`() {
        assertThat(keptFrozen).isEqualTo(keptDigest)
        assertThat(unrecordedFrozen).isEqualTo(unrecordedDigest)
        listOf(
            kept to keptFrozen,
            current to currentFrozen,
            unrecorded to unrecordedFrozen,
        ).forEach { (target, frozen) ->
            val approvals = approvals(target)
            assertThat(approvals).isNotEmpty()
            assertThat(approvals.map { it.get("digest").asText() }).allMatch { it == frozen }
        }
    }

    @Test
    @Order(7)
    @TestSecurity(user = "widget-maker", roles = ["ROLE_OPERATOR"])
    fun `split recovery - an unchanged rewrite keeps the split`() {
        put(split, WIDGET_NAME, "\"1\"")
    }

    @Test
    @Order(8)
    @TestSecurity(
        user = "safety-officer",
        roles = ["ROLE_OPERATOR", "ROLE_WIDGET_SAFETY"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "widget:safety-approve catalog:read"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "iss", value = ISSUER),
            Claim(key = "sub", value = "safety-officer"),
        ],
    )
    fun `split recovery - still refused after the unchanged rewrite`() {
        approve(split, 409, "\"2\"", "split across 2 digest bindings")
        // The 409 reaches any approver: it counts the bindings and names no role (approval evidence stays behind
        // the evidence-reader listing).
        approve(split, 409, "\"2\"", "split across 2 digest bindings", leaks = "SAFETY_OFFICER")
    }

    @Test
    @Order(9)
    @TestSecurity(user = "widget-maker", roles = ["ROLE_OPERATOR"])
    fun `split recovery - new content clears the split, then a revert to approved content restores it`() {
        put(split, "Widget, interim", "\"2\"")
    }

    @Test
    @Order(10)
    @TestSecurity(
        user = "safety-officer",
        roles = ["ROLE_OPERATOR", "ROLE_WIDGET_SAFETY"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "widget:safety-approve catalog:read"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "iss", value = ISSUER),
            Claim(key = "sub", value = "safety-officer"),
        ],
    )
    fun `split recovery - new content leaves no approval standing`() {
        assertThat(approvals(split)).isEmpty()
    }

    @Test
    @Order(11)
    @TestSecurity(user = "widget-maker", roles = ["ROLE_OPERATOR"])
    fun `split recovery - the maker reverts to the content both approvals bound`() {
        put(split, WIDGET_NAME, "\"3\"")
    }

    @Test
    @Order(12)
    @TestSecurity(
        user = "safety-officer",
        roles = ["ROLE_OPERATOR", "ROLE_WIDGET_SAFETY"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "widget:safety-approve catalog:read"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "iss", value = ISSUER),
            Claim(key = "sub", value = "safety-officer"),
        ],
    )
    fun `split recovery - the revert brings the split back`() {
        approve(split, 409, "\"4\"", "split across 2 digest bindings")
    }

    @Test
    @Order(13)
    @TestSecurity(user = "widget-maker", roles = ["ROLE_OPERATOR"])
    fun `split recovery - the maker moves to content never approved on this draft`() {
        put(split, "Widget, final", "\"4\"")
    }

    @Test
    @Order(14)
    @TestSecurity(
        user = "safety-officer",
        roles = ["ROLE_OPERATOR", "ROLE_WIDGET_SAFETY"],
        augmentors = [CatalogScopeIdentityAugmentor::class],
    )
    @OidcSecurity(
        claims = [
            Claim(key = "scope", value = "widget:safety-approve catalog:read"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "iss", value = ISSUER),
            Claim(key = "sub", value = "safety-officer"),
        ],
    )
    fun `split recovery - the draft is approvable again`() {
        assertThat(approvals(split)).isEmpty()
        approve(split, 201, "\"5\"")
    }

    @Test
    @Order(15)
    @TestSecurity(user = "widget-checker", roles = ["ROLE_OPERATOR"])
    fun `split recovery - and publishes`() {
        assertThat(frozen(publish(split, 200, "\"5\""))).isNotBlank()
    }

    /** Publication assigned an effective interval the draft did not have; the frozen digest predates it. */
    private fun frozen(published: JsonNode): String {
        assertThat(published.get("state").asText()).isEqualTo("PUBLISHED")
        assertThat(published.get("effectiveFrom").isNull).isFalse()
        return published.get("approvalDigest").asText()
    }

    private fun draft(code: String): Target {
        val specificationId = create(
            "/api/v2/specifications",
            """{"code":"${code}_SPEC","schemaRef":{"id":"$SCHEMA_ID","version":1}}""",
        )
        val offeringId = create(
            "/api/v2/offerings",
            """{"specificationId":"$specificationId","code":"$code","market":{"countries":["CZ"]}}""",
        )
        val revisionId = create("/api/v2/offerings/$offeringId/revisions", revisionJson(WIDGET_NAME))
        return Target(offeringId, revisionId)
    }

    /**
     * The approval digest recomputed from the stored row, the way `CatalogJson.approvalDigest` builds it, so the
     * test does not share the code under test. [legacy] takes the lock version, otherwise the revision number.
     */
    private fun digest(target: Target, legacy: Boolean): String = connection().use { connection ->
        connection.prepareStatement(
            "SELECT offering_id, revision_no, lock_version, schema_id, schema_version, effective_from, effective_to, " +
                "content FROM catalog_revisions WHERE id = ?",
        ).use { statement ->
            statement.setObject(1, UUID.fromString(target.revisionId))
            statement.executeQuery().use { result ->
                check(result.next())
                catalogJson.sha256(
                    mapper.createObjectNode().apply {
                        put("offeringId", result.getObject("offering_id").toString())
                        put("revisionId", target.revisionId)
                        put("revisionNumber", result.getLong(if (legacy) "lock_version" else "revision_no"))
                        put("schemaId", result.getString("schema_id"))
                        put("schemaVersion", result.getInt("schema_version"))
                        put("effectiveFrom", result.getTimestamp("effective_from")?.toInstant()?.toString())
                        put("effectiveTo", result.getTimestamp("effective_to")?.toInstant()?.toString())
                        set<JsonNode>("content", mapper.readTree(result.getString("content")))
                    },
                )
            }
        }
    }

    private fun recordedLocks(target: Target): List<Long> = connection().use { connection ->
        connection.prepareStatement(
            "SELECT l.lock_revision FROM catalog_revision_role_approval_legacy_locks l " +
                "JOIN catalog_revision_role_approvals a ON a.id = l.approval_id WHERE a.revision_id = ?",
        ).use { statement ->
            statement.setObject(1, UUID.fromString(target.revisionId))
            statement.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getLong(1) else null }.toList() }
        }
    }

    private fun connection(): Connection {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    private fun seedLegacyApproval(target: Target, recorded: Boolean = true): String {
        val digest = digest(target, legacy = true)
        val approvalId = UUID.randomUUID()
        connection().use { connection ->
            connection.prepareStatement(
                "INSERT INTO catalog_revision_role_approvals " +
                    "(id, revision_id, role, issuer, subject, digest, reason, approved_at) " +
                    "VALUES (?, ?, 'SAFETY_OFFICER', ?, 'safety-officer', ?, 'approved before #18049', ?)",
            ).use {
                it.setObject(1, approvalId)
                it.setObject(2, UUID.fromString(target.revisionId))
                it.setString(3, ISSUER)
                it.setString(4, digest)
                it.setTimestamp(5, Timestamp.from(Instant.now()))
                assertThat(it.executeUpdate()).isEqualTo(1)
            }
            if (recorded) {
                connection.prepareStatement(
                    "INSERT INTO catalog_revision_role_approval_legacy_locks (approval_id, lock_revision) VALUES (?, 0)",
                ).use {
                    it.setObject(1, approvalId)
                    assertThat(it.executeUpdate()).isEqualTo(1)
                }
            }
        }
        return digest
    }

    private fun approvals(target: Target): List<JsonNode> = getJson("${target.base}/approvals").toList()

    private fun getJson(path: String): JsonNode = mapper.readTree(
        Given { this } When { get(path) } Then { statusCode(200) } Extract { body().asString() },
    )

    private fun put(target: Target, name: String, ifMatch: String) {
        Given {
            contentType("application/json")
            header("If-Match", ifMatch)
            body(revisionJson(name))
        } When { put(target.base) } Then { statusCode(200) }
    }

    private fun approve(
        target: Target,
        status: Int,
        ifMatch: String,
        bodyContains: String? = null,
        leaks: String? = null,
    ) {
        Given {
            contentType("application/json")
            header("If-Match", ifMatch)
            body("""{"reason":"independent safety review"}""")
        } When { post("${target.base}/approvals/SAFETY_OFFICER") } Then {
            statusCode(status)
            if (bodyContains != null) body(containsString(bodyContains))
            if (leaks != null) body(not(containsString(leaks)))
        }
    }

    private fun publish(target: Target, status: Int, ifMatch: String = "\"1\""): JsonNode = mapper.readTree(
        Given {
            contentType("application/json")
            header("If-Match", ifMatch)
            body("""{"reason":"approved by the declared role"}""")
        } When { post("${target.base}/publish") } Then { statusCode(status) } Extract { body().asString() },
    )

    private fun create(path: String, json: String): String = Given {
        contentType("application/json")
        body(json)
    } When { post(path) } Then { statusCode(201) } Extract { path<String>("id") }

    private fun revisionJson(name: String) =
        """{"schemaRef":{"id":"$SCHEMA_ID","version":1},"name":{"en":"$name"},"attributes":{"readiness":"READY"}}"""

    data class Target(val offeringId: String, val revisionId: String) {
        val base get() = "/api/v2/offerings/$offeringId/revisions/$revisionId"
    }

    companion object {
        const val SCHEMA_ID = "org.openbank.conformance.widget"
        const val ISSUER = "https://example.invalid/safety-issuer"
        const val WIDGET_NAME = "Widget"
        private lateinit var kept: Target
        private lateinit var edited: Target
        private lateinit var current: Target
        private lateinit var unrecorded: Target
        private lateinit var split: Target
        private lateinit var unrecordedDigest: String
        private lateinit var unrecordedFrozen: String
        private lateinit var keptDigest: String
        private lateinit var keptFrozen: String
        private lateinit var currentFrozen: String
    }
}
